use locus_core::chain_routing::ChainIndex;
use locus_core::config_builder::{build_config, Purpose, TestBatchContext};
use locus_core::models::{AppData, Group, MergeGroup, Node};
use locus_core::multicore_planner::{plan_extra_core_with_allocator, CORE_MIHOMO, CORE_XRAY};
use std::collections::hash_map::DefaultHasher;
use std::hash::{Hash, Hasher};
use std::time::Instant;

fn build_synthetic_app_data(node_count: usize) -> AppData {
    let group_count = (node_count / 250).clamp(2, 20);
    let mut groups = Vec::with_capacity(group_count);
    for g in 0..group_count {
        let gid = (g + 1) as i64;
        groups.push(Group {
            id: gid,
            name: format!("Sub-{gid}"),
            subscription_url: format!("https://sub{gid}.example.com/list"),
            enabled: true,
            order: g as i32,
            updated_at: 1_700_000_000,
            user_info: String::new(),
            front_proxy: 0,
            landing_proxy: 0,
            options: if g == 0 {
                r#"{"groupIsSelector":true}"#.to_string()
            } else {
                "{}".to_string()
            },
        });
    }

    let mut nodes = Vec::with_capacity(node_count);
    for i in 0..node_count {
        let id = (i + 1) as i64;
        let group_id = ((i % group_count) + 1) as i64;
        let outbound = if i >= 4 && i % 50 == 0 {
            let hop1 = (i - 2) as i64;
            let hop2 = (i - 1) as i64;
            format!(r#"{{"type":"chain","node_ids":[{hop1},{hop2}]}}"#)
        } else {
            format!(
                r#"{{"type":"vless","server":"10.{}.{}.{}","server_port":443,"uuid":"11111111-1111-1111-1111-111111111111"}}"#,
                (i / 65536) % 256,
                (i / 256) % 256,
                (i % 254) + 1
            )
        };
        nodes.push(Node {
            id,
            group_id,
            name: format!("Node-{id}"),
            outbound,
            share_link: String::new(),
            ping: ((i % 200) + 10) as i32,
            tx: 0,
            rx: 0,
            order: i as i32,
            status: 0,
            metadata: "{}".to_string(),
        });
    }

    let merge_count = 4usize;
    let mut merges = Vec::with_capacity(merge_count);
    for m in 0..merge_count {
        let mid = (m + 1) as i64;
        let picked_nodes: Vec<i64> = (1..=node_count)
            .filter(|idx| idx % (m + 2) == 0)
            .take(500)
            .map(|idx| idx as i64)
            .collect();
        merges.push(MergeGroup {
            id: mid,
            name: format!("Merge-{mid}"),
            node_ids: picked_nodes,
            group_ids: vec![((m % group_count) + 1) as i64],
            mode: if m % 2 == 0 {
                "selector".to_string()
            } else {
                "urltest".to_string()
            },
            selected_id: 1,
        });
    }

    let mut data = AppData {
        nodes,
        groups,
        rules: Vec::new(),
        merges,
        ..AppData::default()
    };
    data.settings.insert("selectedNodeId".into(), "1".into());
    data.settings.insert("selectedGroupId".into(), "1".into());
    data.settings
        .insert("smart.google.target".into(), "merge:1".into());
    data.settings
        .insert("smart.openai.target".into(), "group:1".into());
    data.settings
        .insert("smart.youtube.target".into(), "node:1".into());
    data
}

fn stable_hash(s: &str) -> u64 {
    let mut h = DefaultHasher::new();
    s.hash(&mut h);
    h.finish()
}

#[test]
fn three_core_config_semantic_smoke_100_nodes() {
    let data = build_synthetic_app_data(100);
    let sb = build_config(&data, Purpose::Main, 0, "sec", None).unwrap();
    let sb_val: serde_json::Value = serde_json::from_str(&sb).unwrap();
    assert!(sb_val["outbounds"].as_array().unwrap().len() >= 100);

    let mut xray_data = data.clone();
    xray_data.settings.insert("proxyCore".into(), CORE_XRAY.into());
    let xray_cfg = build_config(&xray_data, Purpose::Test, 1, "", None).unwrap();
    let mut p = 23000u16;
    let plan = plan_extra_core_with_allocator(&xray_cfg, &mut || {
        let cur = p;
        p += 1;
        Ok(cur)
    })
    .unwrap()
    .unwrap();
    assert_eq!(plan.kind, CORE_XRAY);

    let mut mihomo_data = data.clone();
    mihomo_data
        .settings
        .insert("proxyCore".into(), CORE_MIHOMO.into());
    let mihomo_cfg = build_config(&mihomo_data, Purpose::Test, 1, "", None).unwrap();
    let mut p2 = 24000u16;
    let mplan = plan_extra_core_with_allocator(&mihomo_cfg, &mut || {
        let cur = p2;
        p2 += 1;
        Ok(cur)
    })
    .unwrap()
    .unwrap();
    assert_eq!(mplan.kind, CORE_MIHOMO);
}

#[test]
#[ignore = "perf benchmark - run with cargo test --release --test perf_baseline -- --ignored --nocapture"]
fn benchmark_config_build_and_chain_check_scaling() {
    for &n in &[100usize, 1000, 5000] {
        let data = build_synthetic_app_data(n);

        let t0 = Instant::now();
        let index = ChainIndex::new(&data);
        let mut unavailable = 0usize;
        for node in &data.nodes {
            if index.chain_unavailable_reason(node).is_some() {
                unavailable += 1;
            }
        }
        let chain_ms = t0.elapsed().as_secs_f64() * 1000.0;

        let t1 = Instant::now();
        let cfg = build_config(&data, Purpose::Main, 0, "sec", None).unwrap();
        let build_ms = t1.elapsed().as_secs_f64() * 1000.0;

        println!(
            "BENCH n={n} chain_scan_ms={chain_ms:.3} build_config_ms={build_ms:.3} unavailable={unavailable} cfg_bytes={} cfg_hash={:016x}",
            cfg.len(),
            stable_hash(&cfg)
        );
    }

    let data = build_synthetic_app_data(5000);
    let sample_ids: Vec<i64> = (1..=100).collect();
    let t_old = Instant::now();
    let mut old_hashes = Vec::with_capacity(sample_ids.len());
    for &id in &sample_ids {
        let cfg = build_config(&data, Purpose::Test, id, "", None).unwrap();
        old_hashes.push(stable_hash(&cfg));
    }
    let old_ms = t_old.elapsed().as_secs_f64() * 1000.0;

    let t_new = Instant::now();
    let batch = TestBatchContext::new(data).unwrap();
    let mut new_hashes = Vec::with_capacity(sample_ids.len());
    for &id in &sample_ids {
        let cfg = batch.build_for_node(id).unwrap();
        new_hashes.push(stable_hash(&cfg));
    }
    let new_ms = t_new.elapsed().as_secs_f64() * 1000.0;
    assert_eq!(old_hashes, new_hashes, "TestBatchContext output must match build_config byte-for-byte");
    println!(
        "BENCH_TEST_BATCH n=5000 sample=100 old_ms={old_ms:.3} new_ms={new_ms:.3} speedup={:.1}x",
        old_ms / new_ms.max(0.001)
    );
}
