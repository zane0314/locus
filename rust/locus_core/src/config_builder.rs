use crate::chain_routing::{
    chain_target_nodes, derived_group_source_id, raw_chain_ids, raw_route_ids,
    validate_chain_node_settings, validate_chain_target_syntax, ChainIndex, ChainTargets,
};
use crate::models::{AppData, Group, Node};
use crate::multicore_planner::{normalize_core_kind, CORE_SING_BOX, EXPERIMENTAL_CORE_KEY};
use crate::route_math::subtract_routes as subtract_cidrs;
use crate::route_rules::{
    effective_smart_packages, is_valid_package_name, parse_smart_rule_line,
    rule_compatibility_warning_types, rule_set_format, smart_policy_keys, smart_target,
    SmartRuleLine,
};
use crate::runtime_logic::smart_target_node_ids;
use crate::subscription_ops::apply_subscription_dns_options;
use indexmap::{IndexMap, IndexSet};
use regex::Regex;
use serde_json::{json, Map, Value};
use std::collections::{HashMap, HashSet};
use std::net::IpAddr;
use url::Url;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Purpose {
    Main,
    Test,
    Export,
}

impl std::str::FromStr for Purpose {
    type Err = String;
    fn from_str(s: &str) -> Result<Self, Self::Err> {
        match s.to_ascii_uppercase().as_str() {
            "MAIN" => Ok(Self::Main),
            "TEST" => Ok(Self::Test),
            "EXPORT" => Ok(Self::Export),
            other => Err(format!("未知构建用途: {other}")),
        }
    }
}

impl Purpose {
    pub fn parse(s: &str) -> Result<Self, String> {
        <Self as std::str::FromStr>::from_str(s)
    }
}

pub fn normalize_transport_host(outbound: &mut Map<String, Value>) {
    let Some(Value::Object(transport)) = outbound.get_mut("transport") else {
        return;
    };
    let ttype = transport
        .get("type")
        .and_then(Value::as_str)
        .unwrap_or("");
    if !matches!(ttype, "httpupgrade" | "xhttp") {
        return;
    }
    if transport
        .get("host")
        .and_then(Value::as_str)
        .is_some_and(|s| !s.trim().is_empty())
    {
        return;
    }
    let host = match transport.get("headers").and_then(Value::as_object) {
        Some(headers) => match headers.get("Host") {
            Some(Value::String(s)) => s.clone(),
            Some(Value::Array(a)) => a
                .first()
                .and_then(Value::as_str)
                .unwrap_or("")
                .to_string(),
            _ => String::new(),
        },
        None => return,
    };
    if !host.trim().is_empty() {
        transport.insert("host".into(), Value::String(host));
        let remove_headers = if let Some(Value::Object(headers)) = transport.get_mut("headers") {
            headers.shift_remove("Host");
            headers.is_empty()
        } else {
            false
        };
        if remove_headers {
            transport.shift_remove("headers");
        }
    }
}

pub fn merge_json(base: &mut Map<String, Value>, custom: &Map<String, Value>) {
    for (raw_key, value) in custom {
        if let Value::Array(arr) = value {
            if raw_key.starts_with('+') || raw_key.ends_with('+') {
                let stripped = raw_key.strip_prefix('+').unwrap_or(raw_key);
                let key = stripped.strip_suffix('+').unwrap_or(stripped);
                let orig = base
                    .get(key)
                    .and_then(Value::as_array)
                    .cloned()
                    .unwrap_or_default();
                let mut result = Vec::with_capacity(arr.len() + orig.len());
                if raw_key.starts_with('+') {
                    result.extend(arr.iter().cloned());
                    result.extend(orig);
                } else {
                    result.extend(orig);
                    result.extend(arr.iter().cloned());
                }
                base.insert(key.to_string(), Value::Array(result));
                continue;
            }
        }
        if let Value::Object(custom_sub) = value {
            if let Some(Value::Object(base_sub)) = base.get_mut(raw_key) {
                merge_json(base_sub, custom_sub);
                continue;
            }
        }
        base.insert(raw_key.clone(), value.clone());
    }
}

pub fn normalize_advanced(rule: &mut Map<String, Value>) -> Result<(), String> {
    let split_tokens = |text: &str| -> Vec<String> {
        text.split(|c: char| c.is_whitespace() || c == ',')
            .filter(|s| !s.is_empty())
            .map(str::to_string)
            .collect()
    };

    for key in ["port", "source_port"] {
        if let Some(text) = rule.get(key).and_then(Value::as_str).map(str::to_string) {
            let mut ports: Vec<Value> = Vec::new();
            let mut ranges: Vec<Value> = Vec::new();
            for value in split_tokens(&text) {
                if value.contains(':') || value.contains('-') {
                    let norm = value.replace('-', ":");
                    let parts: Vec<&str> = norm.split(':').collect();
                    if parts.len() != 2 {
                        return Err("端口范围无效".to_string());
                    }
                    let a = parts[0]
                        .parse::<i32>()
                        .map_err(|_| "端口范围无效".to_string())?;
                    let b = parts[1]
                        .parse::<i32>()
                        .map_err(|_| "端口范围无效".to_string())?;
                    if !(1..=65535).contains(&a) || !(1..=65535).contains(&b) || a > b {
                        return Err("端口范围无效".to_string());
                    }
                    ranges.push(Value::String(format!("{a}:{b}")));
                } else {
                    let p = value
                        .parse::<i32>()
                        .ok()
                        .filter(|p| (1..=65535).contains(p))
                        .ok_or_else(|| "STATE:端口范围无效".to_string())?;
                    ports.push(Value::Number(p.into()));
                }
            }
            rule.shift_remove(key);
            if !ports.is_empty() {
                rule.insert(key.to_string(), Value::Array(ports));
            }
            if !ranges.is_empty() {
                rule.insert(format!("{key}_range"), Value::Array(ranges));
            }
        }
    }

    for key in [
        "source_ip_cidr",
        "protocol",
        "rule_set",
        "network",
        "domain",
        "domain_suffix",
        "domain_keyword",
        "domain_regex",
        "process_name",
        "process_path",
        "package_name",
    ] {
        if let Some(text) = rule.get(key).and_then(Value::as_str).map(str::to_string) {
            let values: Vec<Value> = if key == "domain_regex" {
                text.lines()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(|s| Value::String(s.to_string()))
                    .collect()
            } else {
                split_tokens(&text).into_iter().map(Value::String).collect()
            };
            rule.insert(key.to_string(), Value::Array(values));
        }
    }

    if let Some(Value::Array(arr)) = rule.get("network") {
        for v in arr {
            let s = v
                .as_str()
                .ok_or_else(|| "网络须为 tcp 或 udp".to_string())?;
            if s != "tcp" && s != "udp" {
                return Err("网络须为 tcp 或 udp".to_string());
            }
        }
    }
    Ok(())
}

pub fn target_warnings(data: &AppData) -> Vec<String> {
    let chain_index = ChainIndex::new(data);
    target_warnings_with_index(data, &chain_index)
}

fn target_warnings_with_index(data: &AppData, chain_index: &ChainIndex<'_>) -> Vec<String> {
    let enabled_groups: HashSet<i64> = data
        .groups
        .iter()
        .filter(|g| g.enabled)
        .map(|g| g.id)
        .collect();
    let sub_groups: HashSet<i64> = data
        .groups
        .iter()
        .filter(|g| g.enabled && !g.subscription_url.trim().is_empty())
        .map(|g| g.id)
        .collect();
    let eligible_nodes: Vec<&Node> = data
        .nodes
        .iter()
        .filter(|n| {
            enabled_groups.contains(&n.group_id)
                && chain_index.chain_unavailable_reason(n).is_none()
                && serde_json::from_str::<Value>(&n.outbound)
                    .ok()
                    .and_then(|v| v.get("type").and_then(Value::as_str).map(|s| s != "custom"))
                    .unwrap_or(true)
        })
        .collect();
    let eligible_node_ids: HashSet<i64> = eligible_nodes.iter().map(|n| n.id).collect();
    let eligible_group_ids: HashSet<i64> = eligible_nodes.iter().map(|n| n.group_id).collect();
    let auto_empty = !eligible_group_ids.iter().any(|gid| sub_groups.contains(gid));
    let mut out = Vec::new();
    for service in smart_policy_keys(data) {
        let choice = smart_target(data, &service);
        if matches!(choice.as_str(), "off" | "proxy" | "direct" | "block") {
            continue;
        }
        let unavailable = if choice == "auto" {
            auto_empty
        } else if let Some(rest) = choice.strip_prefix("group:") {
            match rest.parse::<i64>() {
                Ok(gid) if gid > 0 => !eligible_group_ids.contains(&gid),
                _ => true,
            }
        } else if let Some(rest) = choice.strip_prefix("node:") {
            match rest.parse::<i64>() {
                Ok(nid) if nid > 0 => !eligible_node_ids.contains(&nid),
                _ => true,
            }
        } else if let Some(rest) = choice.strip_prefix("merge:") {
            match rest.parse::<i64>() {
                Ok(mid) if mid > 0 => data
                    .merges
                    .iter()
                    .find(|mg| mg.id == mid)
                    .map(|mg| {
                        !mg.node_ids.iter().any(|nid| eligible_node_ids.contains(nid))
                            && !mg
                                .group_ids
                                .iter()
                                .any(|gid| eligible_group_ids.contains(gid))
                    })
                    .unwrap_or(true),
                _ => true,
            }
        } else {
            true
        };
        if unavailable {
            out.push(format!("{service}：目标节点不可用（没有可用节点），规则已跳过"));
        }
    }
    out
}

pub fn warnings(data: &AppData) -> Vec<String> {
    let chain_index = ChainIndex::new(data);
    let mut out = Vec::new();
    for node in &data.nodes {
        if let Some(reason) = chain_index.chain_unavailable_reason(node) {
            out.push(format!("{}：{reason}", node.name));
        }
    }
    out.extend(target_warnings_with_index(data, &chain_index));
    for service in smart_policy_keys(data) {
        if smart_target(data, &service) == "off" {
            continue;
        }
        let smart_url = data.setting(&format!("smartUrl.{service}"));
        if !rule_set_format(smart_url).is_empty() {
            continue;
        }
        let rules = data.setting(&format!("smartRules.{service}"));
        for t in rule_compatibility_warning_types(rules) {
            out.push(format!(
                "{service}：此规则格式暂不支持 {t}；该类条目保留但不参与匹配，其余有效规则仍生效"
            ));
        }
    }
    out
}

fn parse_port(s: &str) -> Result<i32, String> {
    s.parse::<i32>()
        .ok()
        .filter(|p| (1..=65535).contains(p))
        .ok_or_else(|| "STATE:端口须为 1–65535 的整数".to_string())
}

fn dns_server(address: &str, tag: &str, detour: &str) -> Result<Value, String> {
    let mut obj = Map::new();
    obj.insert("tag".into(), Value::String(tag.to_string()));
    if address == "local" {
        obj.insert("type".into(), Value::String("local".to_string()));
        return Ok(Value::Object(obj));
    }
    let with_scheme = if address.contains("://") {
        address.to_string()
    } else {
        format!("udp://{address}")
    };
    let uri = Url::parse(&with_scheme).map_err(|_| "DNS 地址无效".to_string())?;
    let host = uri
        .host_str()
        .ok_or_else(|| "DNS 地址无效".to_string())?
        .to_string();
    let scheme = uri.scheme();
    if !matches!(scheme, "https" | "tls" | "tcp" | "udp") {
        return Err("DNS 协议不支持".to_string());
    }
    obj.insert("type".into(), Value::String(scheme.to_string()));
    obj.insert("server".into(), Value::String(host));
    if detour != "direct" {
        obj.insert("detour".into(), Value::String(detour.to_string()));
    }
    if let Some(p) = uri.port() {
        obj.insert("server_port".into(), Value::Number(p.into()));
    }
    if scheme == "https" {
        let raw_after = with_scheme
            .find("://")
            .map(|i| &with_scheme[i + 3..])
            .unwrap_or("");
        let has_explicit_slash = raw_after.contains('/');
        let path = if !has_explicit_slash || uri.path().trim().is_empty() {
            "/dns-query"
        } else {
            uri.path()
        };
        obj.insert("path".into(), Value::String(path.to_string()));
    }
    Ok(Value::Object(obj))
}

fn parse_hosts(text: &str) -> Result<Map<String, Value>, String> {
    if text.trim().starts_with('{') {
        let v: Value = serde_json::from_str(text).map_err(|e| format!("Hosts JSON 无效: {e}"))?;
        return v
            .as_object()
            .cloned()
            .ok_or_else(|| "Hosts 必须是对象".to_string());
    }
    let mut map: IndexMap<String, IndexSet<String>> = IndexMap::new();
    for line in text.lines() {
        let content = line.split('#').next().unwrap_or("").trim();
        let words: Vec<&str> = content.split_whitespace().collect();
        if words.len() > 1 && !words[0].is_empty() {
            let ip = words[0];
            let valid_ip = if ip.contains(':') {
                ip.bytes().all(|b| b.is_ascii_hexdigit() || b == b':')
                    && ip.parse::<IpAddr>().is_ok()
            } else {
                let parts: Vec<&str> = ip.split('.').collect();
                parts.len() == 4 && parts.iter().all(|p| p.parse::<u8>().is_ok())
            };
            if !valid_ip {
                return Err("Hosts IP无效".to_string());
            }
            for &domain in &words[1..] {
                if domain.is_empty() || domain.contains('/') {
                    return Err("Hosts域名无效".to_string());
                }
                map.entry(domain.to_string())
                    .or_default()
                    .insert(ip.to_string());
            }
        }
    }
    let mut out = Map::new();
    for (domain, ips) in map {
        out.insert(
            domain,
            Value::Array(ips.into_iter().map(Value::String).collect()),
        );
    }
    Ok(out)
}

const DEFAULT_WIREGUARD_WORKERS: i64 = 2;

fn ensure_wireguard_workers(obj: &mut Map<String, Value>) {
    let valid_explicit = obj
        .get("workers")
        .and_then(Value::as_i64)
        .is_some_and(|w| w > 0);
    if !valid_explicit {
        obj.insert("workers".into(), Value::Number(DEFAULT_WIREGUARD_WORKERS.into()));
    }
}

fn wireguard_endpoint(item: &Map<String, Value>) -> Result<Value, String> {
    if item.contains_key("address") && item.contains_key("peers") {
        let mut result = item.clone();
        ensure_wireguard_workers(&mut result);
        return Ok(Value::Object(result));
    }
    let server = item
        .get("server")
        .and_then(Value::as_str)
        .ok_or_else(|| "WireGuard 缺少 server".to_string())?;
    let port = item
        .get("server_port")
        .and_then(Value::as_i64)
        .ok_or_else(|| "WireGuard 缺少 server_port".to_string())?;
    let pub_key = item
        .get("peer_public_key")
        .and_then(Value::as_str)
        .ok_or_else(|| "WireGuard 缺少 peer_public_key".to_string())?;
    let local_address = item
        .get("local_address")
        .cloned()
        .ok_or_else(|| "WireGuard 缺少 local_address".to_string())?;

    let mut peer = Map::new();
    peer.insert("address".into(), Value::String(server.to_string()));
    peer.insert("port".into(), Value::Number(port.into()));
    peer.insert("public_key".into(), Value::String(pub_key.to_string()));
    peer.insert("allowed_ips".into(), json!(["0.0.0.0/0", "::/0"]));
    for key in ["pre_shared_key", "reserved"] {
        if let Some(v) = item.get(key) {
            peer.insert(key.to_string(), v.clone());
        }
    }
    let mut result = item.clone();
    result.insert("address".into(), local_address);
    result.insert("peers".into(), Value::Array(vec![Value::Object(peer)]));
    for key in [
        "server",
        "server_port",
        "peer_public_key",
        "pre_shared_key",
        "reserved",
        "local_address",
    ] {
        result.shift_remove(key);
    }
    ensure_wireguard_workers(&mut result);
    Ok(Value::Object(result))
}

fn apply_hysteria_ports(outbound: &mut Map<String, Value>, raw: &str) -> Result<(), String> {
    if raw.len() > 65536 {
        return Err("跳跃端口列表过长".to_string());
    }
    let parse_single = |v: &str| -> Result<i32, String> {
        if v.is_empty() || v.len() > 5 || !v.bytes().all(|b| b.is_ascii_digit()) {
            return Err("跳跃端口无效".to_string());
        }
        let n = v.parse::<i32>().map_err(|_| "跳跃端口无效".to_string())?;
        if !(1..=65535).contains(&n) {
            return Err("跳跃端口无效".to_string());
        }
        Ok(n)
    };
    let mut ranges: Vec<(i32, i32)> = Vec::new();
    let mut total: i64 = 0;
    for item in raw.split(',') {
        let norm = item.trim().replace('-', ":");
        let parts: Vec<&str> = norm.split(':').collect();
        if parts.is_empty() || parts.len() > 2 {
            return Err("跳跃端口无效".to_string());
        }
        let start = parse_single(parts[0])?;
        let end = if parts.len() == 2 {
            parse_single(parts[1])?
        } else {
            start
        };
        if start > end {
            return Err("跳跃端口范围倒序".to_string());
        }
        total += (end - start + 1) as i64;
        ranges.push((start, end));
    }
    if total > 65535 {
        return Err("跳跃端口总数超限".to_string());
    }
    if ranges.len() == 1 && ranges[0].0 == ranges[0].1 {
        outbound.insert("server_port".into(), Value::Number(ranges[0].0.into()));
        outbound.shift_remove("server_ports");
    } else {
        outbound.shift_remove("server_port");
        outbound.insert(
            "server_ports".into(),
            Value::Array(
                ranges
                    .into_iter()
                    .map(|(a, b)| Value::String(format!("{a}:{b}")))
                    .collect(),
            ),
        );
    }
    Ok(())
}

fn url_test_options(item: &mut Map<String, Value>, data: &AppData) -> Result<(), String> {
    let interval = data.setting("urlTestInterval");
    let interval_re = Regex::new(r"^[1-9][0-9]*(ms|s|m|h)$").unwrap();
    if !interval_re.is_match(interval) {
        return Err("URLTest 间隔无效".to_string());
    }
    let digits_end = interval.bytes().take_while(|b| b.is_ascii_digit()).count();
    let count: u64 = interval[..digits_end]
        .parse()
        .map_err(|_| "URLTest 间隔无效".to_string())?;
    let unit_ms: u64 = match &interval[digits_end..] {
        "ms" => 1,
        "s" => 1_000,
        "m" => 60_000,
        "h" => 3_600_000,
        _ => return Err("URLTest 间隔无效".to_string()),
    };
    let interval_ms = count
        .checked_mul(unit_ms)
        .ok_or_else(|| "URLTest 间隔无效".to_string())?;
    let tolerance = data
        .setting("urlTestTolerance")
        .parse::<i32>()
        .map_err(|_| "URLTest 容差须为 0–65535".to_string())?;
    if !(0..=65535).contains(&tolerance) {
        return Err("URLTest 容差须为 0–65535".to_string());
    }
    let timeout_ms = data
        .setting("testTimeout")
        .parse::<i32>()
        .unwrap_or(crate::models::TEST_TIMEOUT_MS)
        .clamp(1000, 15_000);
    let concurrency = data
        .setting("testConcurrency")
        .parse::<i32>()
        .unwrap_or(crate::models::TEST_CONCURRENCY)
        .clamp(1, 16);
    item.insert("url".into(), Value::String(data.setting("testUrl").to_string()));
    item.insert("interval".into(), Value::String(interval.to_string()));
    if interval_ms > 30 * 60_000 {
        item.insert("idle_timeout".into(), Value::String(interval.to_string()));
    }
    item.insert("tolerance".into(), Value::Number(tolerance.into()));
    item.insert("timeout".into(), Value::String(format!("{timeout_ms}ms")));
    item.insert("concurrency".into(), Value::Number(concurrency.into()));
    Ok(())
}

fn parse_obj(s: &str) -> Result<Map<String, Value>, String> {
    let v: Value = serde_json::from_str(s).map_err(|e| format!("JSON 解析失败: {e}"))?;
    v.as_object()
        .cloned()
        .ok_or_else(|| "JSON 必须是对象".to_string())
}

struct BeanCache<'a> {
    nodes_by_id: &'a HashMap<i64, &'a Node>,
    parsed: HashMap<i64, Map<String, Value>>,
}

impl<'a> BeanCache<'a> {
    fn eager(nodes: &'a [Node], nodes_by_id: &'a HashMap<i64, &'a Node>) -> Result<Self, String> {
        let mut parsed = HashMap::with_capacity(nodes.len());
        for n in nodes {
            parsed.insert(n.id, parse_obj(&n.outbound)?);
        }
        Ok(Self {
            nodes_by_id,
            parsed,
        })
    }

    fn lazy(nodes_by_id: &'a HashMap<i64, &'a Node>) -> Self {
        Self {
            nodes_by_id,
            parsed: HashMap::with_capacity(4),
        }
    }

    fn get(&mut self, id: i64) -> Result<&Map<String, Value>, String> {
        if !self.parsed.contains_key(&id) {
            let node = self
                .nodes_by_id
                .get(&id)
                .copied()
                .ok_or_else(|| format!("节点不存在: {id}"))?;
            let obj = parse_obj(&node.outbound)?;
            self.parsed.insert(id, obj);
        }
        Ok(&self.parsed[&id])
    }

    fn is_custom_cached(&self, id: i64) -> bool {
        self.parsed
            .get(&id)
            .and_then(|m| m.get("type"))
            .and_then(Value::as_str)
            == Some("custom")
    }
}

enum SourceIndex<'a> {
    Borrowed {
        idx: &'a HashMap<(i64, String), usize>,
        nodes: &'a [Node],
    },
    Owned(HashMap<(i64, String), &'a Node>),
}

impl<'a> SourceIndex<'a> {
    fn get(&self, group_id: i64, tag: &str) -> Option<&'a Node> {
        match self {
            SourceIndex::Borrowed { idx, nodes } => idx
                .get(&(group_id, tag.to_string()))
                .and_then(|&i| nodes.get(i)),
            SourceIndex::Owned(map) => map.get(&(group_id, tag.to_string())).copied(),
        }
    }
}

/// Pre-indexed snapshot for fast batch test config generation without re-parsing
/// `AppData` or all node outbounds/metadata on every node.
pub struct TestBatchContext {
    data: AppData,
    nodes_by_id_idx: HashMap<i64, usize>,
    sources_idx: HashMap<(i64, String), usize>,
    group_has_chain: HashMap<i64, bool>,
}

impl TestBatchContext {
    pub fn new(data: AppData) -> Result<Self, String> {
        validate_chain_target_syntax(&data)?;
        let mode = data.setting("routeMode");
        if !matches!(mode, "rule" | "global" | "direct") {
            return Err("路由模式无效".to_string());
        }
        let service_mode = data.setting("serviceMode");
        if !matches!(service_mode, "vpn" | "proxy") {
            return Err("服务模式无效".to_string());
        }
        let mut nodes_by_id_idx = HashMap::with_capacity(data.nodes.len());
        for (idx, n) in data.nodes.iter().enumerate() {
            nodes_by_id_idx.insert(n.id, idx);
        }
        let mut sources_idx: HashMap<(i64, String), usize> = HashMap::new();
        for (idx, n) in data.nodes.iter().enumerate().rev() {
            if n.metadata.contains("sourceTag") || n.metadata.contains("\\u") {
                let meta = parse_obj(&n.metadata)?;
                if let Some(st) = meta
                    .get("sourceTag")
                    .and_then(Value::as_str)
                    .filter(|s| !s.trim().is_empty())
                {
                    sources_idx.insert((n.group_id, st.to_string()), idx);
                }
            }
        }
        let mut group_has_chain = HashMap::with_capacity(data.groups.len());
        for g in &data.groups {
            let targets = crate::chain_routing::group_chain_targets(g);
            let has_chain = targets != ChainTargets::default() || derived_group_source_id(g) > 0;
            group_has_chain.insert(g.id, has_chain);
        }
        Ok(Self {
            data,
            nodes_by_id_idx,
            sources_idx,
            group_has_chain,
        })
    }

    fn node_needs_chain_context(&self, node: &Node) -> bool {
        node.metadata.contains("chain")
            || node.outbound.contains("\"chain\"")
            || node.outbound.contains("\"detour\"")
            || node.outbound.contains("\\u")
            || node.metadata.contains("\\u")
            || self
                .group_has_chain
                .get(&node.group_id)
                .copied()
                .unwrap_or(false)
    }

    pub fn build_for_node(&self, test_node_id: i64) -> Result<String, String> {
        build_config_impl(&self.data, Purpose::Test, test_node_id, "", None, Some(self))
    }
}

pub fn build_config(
    data: &AppData,
    purpose: Purpose,
    test_node_id: i64,
    runtime_secret: &str,
    installed_packages: Option<&HashSet<String>>,
) -> Result<String, String> {
    build_config_impl(data, purpose, test_node_id, runtime_secret, installed_packages, None)
}

fn build_config_impl(
    data: &AppData,
    purpose: Purpose,
    test_node_id: i64,
    runtime_secret: &str,
    installed_packages: Option<&HashSet<String>>,
    batch_ctx: Option<&TestBatchContext>,
) -> Result<String, String> {
    let testing = purpose == Purpose::Test;
    if batch_ctx.is_none() {
        validate_chain_target_syntax(data)?;
    }
    let mode = data.setting("routeMode");
    if !matches!(mode, "rule" | "global" | "direct") {
        return Err("路由模式无效".to_string());
    }
    let service_mode = data.setting("serviceMode");
    if !matches!(service_mode, "vpn" | "proxy") {
        return Err("服务模式无效".to_string());
    }

    let chosen_idx_fast = if testing {
        if let Some(ctx) = batch_ctx {
            if data.nodes.is_empty() {
                return Err("没有启用分组中的可用节点".to_string());
            }
            Some(
                *ctx.nodes_by_id_idx
                    .get(&test_node_id)
                    .ok_or_else(|| "STATE:测速节点不存在".to_string())?,
            )
        } else {
            None
        }
    } else {
        None
    };

    let chosen_needs_chain = if let Some(idx) = chosen_idx_fast {
        batch_ctx
            .unwrap()
            .node_needs_chain_context(&data.nodes[idx])
    } else {
        true
    };
    let nodes_by_id: HashMap<i64, &Node> = if let Some(idx) = chosen_idx_fast {
        if !chosen_needs_chain {
            let chosen = &data.nodes[idx];
            let mut m = HashMap::with_capacity(1);
            m.insert(chosen.id, chosen);
            m
        } else {
            data.nodes.iter().map(|n| (n.id, n)).collect()
        }
    } else {
        data.nodes.iter().map(|n| (n.id, n)).collect()
    };
    let groups_by_id: HashMap<i64, &Group> = if testing {
        HashMap::new()
    } else {
        data.groups.iter().map(|g| (g.id, g)).collect()
    };
    let mut beans = if testing {
        BeanCache::lazy(&nodes_by_id)
    } else {
        BeanCache::eager(&data.nodes, &nodes_by_id)?
    };
    let sources: SourceIndex<'_> = if let Some(ctx) = batch_ctx {
        SourceIndex::Borrowed {
            idx: &ctx.sources_idx,
            nodes: &data.nodes,
        }
    } else {
        let mut s: HashMap<(i64, String), &Node> = HashMap::new();
        for n in data.nodes.iter().rev() {
            if n.metadata.contains("sourceTag") || n.metadata.contains("\\u") {
                let meta = parse_obj(&n.metadata)?;
                if let Some(st) = meta
                    .get("sourceTag")
                    .and_then(Value::as_str)
                    .filter(|st| !st.trim().is_empty())
                {
                    s.insert((n.group_id, st.to_string()), n);
                }
            }
        }
        SourceIndex::Owned(s)
    };

    let sub_groups: HashSet<i64> = if testing {
        HashSet::new()
    } else {
        data.groups
            .iter()
            .filter(|g| g.enabled && !g.subscription_url.trim().is_empty())
            .map(|g| g.id)
            .collect()
    };
    let fake_dns_fallback = data.bool_setting("fakeDNS", Some(true));
    let fake_dns = !testing && mode != "direct" && data.bool_setting("fakeDns", Some(fake_dns_fallback));

    if !testing {
        if let Some(g) = groups_by_id.get(&data.selected_group_id()) {
            if g.enabled && derived_group_source_id(g) > 0
                && !data.nodes.iter().any(|n| n.group_id == g.id)
            {
                return Err("当前链式分组没有可用成员，请修复源分组".to_string());
            }
        }
    }

    let eligible: Vec<&Node> = if testing {
        if data.nodes.is_empty() {
            return Err("没有启用分组中的可用节点".to_string());
        }
        Vec::new()
    } else {
        let list: Vec<&Node> = data
            .nodes
            .iter()
            .filter(|n| groups_by_id.get(&n.group_id).is_some_and(|g| g.enabled))
            .collect();
        if list.is_empty() {
            return Err("没有启用分组中的可用节点".to_string());
        }
        list
    };
    let mut eligible_by_group: HashMap<i64, Vec<&Node>> = HashMap::new();
    if !testing {
        for &n in &eligible {
            eligible_by_group.entry(n.group_id).or_default().push(n);
        }
    }

    let auto = !testing && data.bool_setting("homeAutoSelect", None);
    let chosen: &Node = if testing {
        if let Some(idx) = chosen_idx_fast {
            &data.nodes[idx]
        } else {
            nodes_by_id
                .get(&test_node_id)
                .copied()
                .ok_or_else(|| "STATE:测速节点不存在".to_string())?
        }
    } else {
        let home_eligible: Vec<&Node> = if auto {
            eligible
                .iter()
                .copied()
                .filter(|n| !beans.is_custom_cached(n.id))
                .collect()
        } else {
            eligible.clone()
        };
        if home_eligible.is_empty() {
            return Err("没有可自动选择的节点".to_string());
        }
        home_eligible
            .iter()
            .copied()
            .find(|n| n.id == data.selected_node_id())
            .or_else(|| {
                home_eligible
                    .iter()
                    .copied()
                    .find(|n| n.group_id == data.selected_group_id())
            })
            .unwrap_or(home_eligible[0])
    };

    if beans.get(chosen.id)?.get("type").and_then(Value::as_str) == Some("custom") {
        let cfg = beans
            .get(chosen.id)?
            .get("config")
            .and_then(Value::as_object)
            .ok_or_else(|| "自定义配置缺少 config".to_string())?
            .clone();
        return custom_config(&cfg, data, purpose, runtime_secret);
    }

    let nodes: Vec<&Node> = if testing {
        vec![chosen]
    } else {
        eligible
            .iter()
            .copied()
            .filter(|n| !beans.is_custom_cached(n.id))
            .collect()
    };
    if nodes.is_empty() {
        return Err("没有可用节点".to_string());
    }

    let chain_index = if !testing || chosen_needs_chain {
        Some(ChainIndex::new(data))
    } else {
        None
    };
    let mut dynamic_chains = false;
    let mut dynamic_chain_tags: HashSet<String> = HashSet::new();
    let mut out: Vec<Value> = Vec::new();
    let mut endpoints: Vec<Value> = Vec::new();
    let mut emitted: HashSet<String> = HashSet::new();
    let mut source_node_ids: HashMap<String, i64> = HashMap::new();
    let mut raw_paths: HashMap<i64, Vec<i64>> = HashMap::new();

    let add_outbound = |mut item: Map<String, Value>,
                        out_vec: &mut Vec<Value>,
                        ep_vec: &mut Vec<Value>|
     -> Result<(), String> {
        normalize_transport_host(&mut item);
        let otype = item
            .get("type")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string();
        if otype == "hysteria2" {
            if let Some(Value::Array(ports)) = item.get("server_ports").cloned() {
                if !ports.is_empty() {
                    let joined: Vec<String> = ports
                        .iter()
                        .filter_map(|v| v.as_str().map(str::to_string))
                        .collect();
                    if joined.len() == ports.len() {
                        apply_hysteria_ports(&mut item, &joined.join(","))?;
                    }
                }
            }
        }
        if otype == "ssh" && item.contains_key("username") {
            if !item.contains_key("user") {
                if let Some(u) = item.get("username").cloned() {
                    item.insert("user".into(), u);
                }
            }
            item.shift_remove("username");
        }
        if data.bool_setting("globalAllowInsecure", None) {
            if let Some(Value::Object(tls)) = item.get_mut("tls") {
                tls.insert("insecure".into(), Value::Bool(true));
            }
        }
        if data.bool_setting("enableTLSFragment", None) {
            if let Some(Value::Object(tls)) = item.get_mut("tls") {
                if tls.get("enabled").and_then(Value::as_bool).unwrap_or(false)
                    && !tls.contains_key("fragment")
                    && !tls
                        .get("record_fragment")
                        .and_then(Value::as_bool)
                        .unwrap_or(false)
                {
                    tls.insert("fragment".into(), Value::Bool(true));
                }
            }
        }
        if data.bool_setting("muxEnabled", None)
            && matches!(otype.as_str(), "shadowsocks" | "vmess" | "vless" | "trojan")
            && !item.contains_key("multiplex")
        {
            let streams = data
                .setting("muxMaxStreams")
                .parse::<i32>()
                .map_err(|_| "Mux流数量无效".to_string())?;
            if streams <= 0 {
                return Err("Mux流数量无效".to_string());
            }
            let protocol = data.setting("muxProtocol");
            if !matches!(protocol, "h2mux" | "smux" | "yamux") {
                return Err("Mux协议无效".to_string());
            }
            item.insert(
                "multiplex".into(),
                json!({
                    "enabled": true,
                    "protocol": protocol,
                    "max_streams": streams,
                    "padding": data.bool_setting("muxPadding", None),
                }),
            );
        }
        if otype == "wireguard" {
            ep_vec.push(wireguard_endpoint(&item)?);
        } else {
            out_vec.push(Value::Object(item));
        }
        Ok(())
    };

    type AddOutboundFn<'a> =
        &'a dyn Fn(Map<String, Value>, &mut Vec<Value>, &mut Vec<Value>) -> Result<(), String>;

    #[allow(clippy::too_many_arguments)]
    fn emit_path(
        ids: &[i64],
        tag: &str,
        upstream: Option<&str>,
        active: &mut HashSet<i64>,
        data: &AppData,
        nodes_by_id: &HashMap<i64, &Node>,
        beans: &mut BeanCache<'_>,
        sources: &SourceIndex<'_>,
        raw_paths: &mut HashMap<i64, Vec<i64>>,
        emitted: &mut HashSet<String>,
        source_node_ids: &mut HashMap<String, i64>,
        out: &mut Vec<Value>,
        endpoints: &mut Vec<Value>,
        add_outbound: AddOutboundFn<'_>,
    ) -> Result<String, String> {
        let uniq: HashSet<i64> = ids.iter().copied().collect();
        if ids.is_empty() || uniq.len() != ids.len() {
            return Err("代理链为空或节点重复".to_string());
        }
        if emitted.contains(tag) {
            return Ok(tag.to_string());
        }
        let mut previous: Option<String> = upstream.map(str::to_string);
        for (index, &id) in ids.iter().enumerate() {
            if active.len() >= 64 || !active.insert(id) {
                return Err("代理链引用循环或过深".to_string());
            }
            let n = nodes_by_id
                .get(&id)
                .copied()
                .ok_or_else(|| format!("代理链节点不存在: {id}"))?;
            let mut item = beans.get(id)?.clone();
            let current = if index + 1 == ids.len() {
                tag.to_string()
            } else {
                format!("{tag}-chain-{}", ids.len() - 1 - index)
            };
            if let Some(ref prev) = previous {
                if item.contains_key("detour") {
                    return Err("代理链与节点原有 detour 冲突".to_string());
                }
                item.insert("detour".into(), Value::String(prev.clone()));
            } else if let Some(detour) = item
                .get("detour")
                .and_then(Value::as_str)
                .map(str::to_string)
            {
                if detour != "direct" {
                    let src = sources
                        .get(n.group_id, &detour)
                        .ok_or_else(|| "代理链原始 detour 目标不存在".to_string())?;
                    let dep = format!("{tag}-source-{id}");
                    let src_path = if let Some(p) = raw_paths.get(&src.id) {
                        p.clone()
                    } else {
                        let mut a = HashSet::new();
                        let p = raw_chain_ids(data, src.id, &mut a, false, nodes_by_id)?;
                        raw_paths.insert(src.id, p.clone());
                        p
                    };
                    emit_path(
                        &src_path,
                        &dep,
                        None,
                        active,
                        data,
                        nodes_by_id,
                        beans,
                        sources,
                        raw_paths,
                        emitted,
                        source_node_ids,
                        out,
                        endpoints,
                        add_outbound,
                    )?;
                    item.insert("detour".into(), Value::String(dep));
                }
            }
            item.insert("tag".into(), Value::String(current.clone()));
            add_outbound(item, out, endpoints)?;
            emitted.insert(current.clone());
            source_node_ids.insert(current.clone(), id);
            active.remove(&id);
            previous = Some(current);
        }
        Ok(tag.to_string())
    }

    for &n in &nodes {
        validate_chain_node_settings(data, n, &nodes_by_id)?;
        if chain_index
            .as_ref()
            .is_some_and(|ci| ci.chain_unavailable_reason(n).is_some())
        {
            let tag = format!("node-{}", n.id);
            out.push(json!({ "type": "block", "tag": tag }));
            emitted.insert(tag);
            continue;
        }
        let targets = chain_index
            .as_ref()
            .map(|ci| ci.effective_chain_targets(n))
            .unwrap_or_default();
        let body = if let Some(p) = raw_paths.get(&n.id) {
            p.clone()
        } else {
            let mut a = HashSet::new();
            let p = raw_chain_ids(data, n.id, &mut a, false, &nodes_by_id)?;
            raw_paths.insert(n.id, p.clone());
            p
        };
        let front_refs = chain_target_nodes(data, &targets.front, false)?;
        let mut fronts: Vec<Vec<i64>> = Vec::with_capacity(front_refs.len());
        for r in &front_refs {
            let p = if let Some(p) = raw_paths.get(&r.id) {
                p.clone()
            } else {
                let mut a = HashSet::new();
                let p = raw_chain_ids(data, r.id, &mut a, false, &nodes_by_id)?;
                raw_paths.insert(r.id, p.clone());
                p
            };
            fronts.push(p);
        }
        let landing_refs = chain_target_nodes(data, &targets.landing, false)?;
        let mut landings: Vec<Vec<i64>> = Vec::with_capacity(landing_refs.len());
        for r in &landing_refs {
            let p = if let Some(p) = raw_paths.get(&r.id) {
                p.clone()
            } else {
                let mut a = HashSet::new();
                let p = raw_chain_ids(data, r.id, &mut a, false, &nodes_by_id)?;
                raw_paths.insert(r.id, p.clone());
                p
            };
            landings.push(p);
        }

        let mut front_ids = HashSet::new();
        for f in &fronts {
            let mut a = HashSet::new();
            for id in raw_route_ids(data, f, &mut a, &nodes_by_id, false)? {
                front_ids.insert(id);
            }
        }
        let mut landing_ids = HashSet::new();
        for l in &landings {
            for &id in l {
                landing_ids.insert(id);
            }
        }
        let body_ids = if front_ids.is_empty() {
            let mut a = HashSet::new();
            raw_route_ids(data, &body, &mut a, &nodes_by_id, false)?
        } else {
            body.clone()
        };
        if body_ids
            .iter()
            .any(|id| front_ids.contains(id) || landing_ids.contains(id))
            || front_ids.intersection(&landing_ids).next().is_some()
        {
            return Err("代理链不能引用自身或重复节点".to_string());
        }

        let front_tag: Option<String> = if targets.front == "none" {
            None
        } else if targets.front.starts_with("group:") {
            dynamic_chains = true;
            let tag = format!("chain-{}-front", n.id);
            let mut candidates = Vec::with_capacity(fronts.len());
            for (i, path) in fronts.iter().enumerate() {
                let ctag = format!("{tag}-{}", front_refs[i].id);
                let mut a = HashSet::new();
                candidates.push(emit_path(
                    path,
                    &ctag,
                    None,
                    &mut a,
                    data,
                    &nodes_by_id,
                    &mut beans,
                    &sources,
                    &mut raw_paths,
                    &mut emitted,
                    &mut source_node_ids,
                    &mut out,
                    &mut endpoints,
                    &add_outbound,
                )?);
            }
            dynamic_chain_tags.insert(tag.clone());
            if purpose == Purpose::Export {
                return Err("自动链路需要 Links 运行时按接入位置测速，请导出固定节点链路".to_string());
            }
            let unavailable = format!("chain-{}-unavailable", n.id);
            if emitted.insert(unavailable.clone()) {
                out.push(json!({ "type": "block", "tag": unavailable }));
            }
            let mut sel_outs = candidates;
            sel_outs.push(unavailable.clone());
            out.push(json!({
                "type": "selector",
                "tag": tag,
                "outbounds": sel_outs,
                "default": unavailable,
                "restore_cache": false,
            }));
            Some(tag)
        } else {
            let rf = front_refs[0];
            let tag = if chain_index
                .as_ref()
                .map(|ci| ci.effective_chain_targets(rf))
                .unwrap_or_default()
                == ChainTargets::default()
            {
                format!("node-{}", rf.id)
            } else {
                format!("chain-{}-front-{}", n.id, rf.id)
            };
            let mut a = HashSet::new();
            Some(emit_path(
                &fronts[0],
                &tag,
                None,
                &mut a,
                data,
                &nodes_by_id,
                &mut beans,
                &sources,
                &mut raw_paths,
                &mut emitted,
                &mut source_node_ids,
                &mut out,
                &mut endpoints,
                &add_outbound,
            )?)
        };

        if targets.landing.starts_with("group:") {
            dynamic_chains = true;
            let hop_tag = format!("node-{}-hop", n.id);
            let mut a = HashSet::new();
            let hop = emit_path(
                &body,
                &hop_tag,
                front_tag.as_deref(),
                &mut a,
                data,
                &nodes_by_id,
                &mut beans,
                &sources,
                &mut raw_paths,
                &mut emitted,
                &mut source_node_ids,
                &mut out,
                &mut endpoints,
                &add_outbound,
            )?;
            let mut candidates = Vec::with_capacity(landings.len());
            for (i, cand) in landing_refs.iter().enumerate() {
                let ctag = format!("chain-{}-landing-{}", n.id, cand.id);
                let mut a2 = HashSet::new();
                candidates.push(emit_path(
                    &landings[i],
                    &ctag,
                    Some(&hop),
                    &mut a2,
                    data,
                    &nodes_by_id,
                    &mut beans,
                    &sources,
                    &mut raw_paths,
                    &mut emitted,
                    &mut source_node_ids,
                    &mut out,
                    &mut endpoints,
                    &add_outbound,
                )?);
            }
            let ntag = format!("node-{}", n.id);
            dynamic_chain_tags.insert(ntag.clone());
            if purpose == Purpose::Export {
                return Err("自动链路需要 Links 运行时按接入位置测速，请导出固定节点链路".to_string());
            }
            let unavailable = format!("chain-{}-unavailable", n.id);
            if emitted.insert(unavailable.clone()) {
                out.push(json!({ "type": "block", "tag": unavailable }));
            }
            let mut sel_outs = candidates;
            sel_outs.push(unavailable.clone());
            out.push(json!({
                "type": "selector",
                "tag": ntag,
                "outbounds": sel_outs,
                "default": unavailable,
                "restore_cache": false,
            }));
            emitted.insert(ntag);
        } else if !landings.is_empty() {
            let hop_tag = format!("node-{}-hop", n.id);
            let mut a = HashSet::new();
            let hop = emit_path(
                &body,
                &hop_tag,
                front_tag.as_deref(),
                &mut a,
                data,
                &nodes_by_id,
                &mut beans,
                &sources,
                &mut raw_paths,
                &mut emitted,
                &mut source_node_ids,
                &mut out,
                &mut endpoints,
                &add_outbound,
            )?;
            let mut a2 = HashSet::new();
            emit_path(
                &landings[0],
                &format!("node-{}", n.id),
                Some(&hop),
                &mut a2,
                data,
                &nodes_by_id,
                &mut beans,
                &sources,
                &mut raw_paths,
                &mut emitted,
                &mut source_node_ids,
                &mut out,
                &mut endpoints,
                &add_outbound,
            )?;
        } else {
            let mut a = HashSet::new();
            emit_path(
                &body,
                &format!("node-{}", n.id),
                front_tag.as_deref(),
                &mut a,
                data,
                &nodes_by_id,
                &mut beans,
                &sources,
                &mut raw_paths,
                &mut emitted,
                &mut source_node_ids,
                &mut out,
                &mut endpoints,
                &add_outbound,
            )?;
        }
    }

    out.push(json!({ "type": "direct", "tag": "direct" }));
    let mut tags: HashSet<String> = nodes.iter().map(|n| format!("node-{}", n.id)).collect();
    tags.insert("direct".to_string());

    if !testing {
        for g in data.groups.iter().filter(|g| g.enabled) {
            let members: Vec<String> = eligible_by_group
                .get(&g.id)
                .map(|list| {
                    list.iter()
                        .filter(|n| !beans.is_custom_cached(n.id))
                        .map(|n| format!("node-{}", n.id))
                        .collect()
                })
                .unwrap_or_default();
            if !members.is_empty() {
                let opts = parse_obj(&g.options).unwrap_or_default();
                let selectable = opts
                    .get("groupIsSelector")
                    .and_then(Value::as_bool)
                    .or_else(|| opts.get("isSelector").and_then(Value::as_bool))
                    .unwrap_or(true);
                let gtag = format!("group-{}", g.id);
                let saved = data.setting_or(&format!("groupSelection.{gtag}"), "");
                let chosen_tag = format!("node-{}", chosen.id);
                let group_default = if selectable && members.iter().any(|m| m == saved) {
                    saved.to_string()
                } else if members.contains(&chosen_tag) {
                    chosen_tag
                } else {
                    members[0].clone()
                };
                let sel_members = if selectable {
                    members
                } else {
                    vec![group_default.clone()]
                };
                out.push(json!({
                    "type": "selector",
                    "tag": gtag,
                    "outbounds": sel_members,
                    "default": group_default,
                }));
                tags.insert(gtag);
            }
        }
        for mg in &data.merges {
            if !matches!(mg.mode.as_str(), "selector" | "urltest") {
                return Err("合并组模式无效".to_string());
            }
            let mg_node_ids: HashSet<i64> = mg.node_ids.iter().copied().collect();
            let mg_group_ids: HashSet<i64> = mg.group_ids.iter().copied().collect();
            let mut members_set = IndexSet::new();
            for &n in &eligible {
                if (mg_node_ids.contains(&n.id) || mg_group_ids.contains(&n.group_id))
                    && chain_index
                        .as_ref()
                        .is_none_or(|ci| ci.chain_unavailable_reason(n).is_none())
                    && !beans.is_custom_cached(n.id)
                {
                    members_set.insert(format!("node-{}", n.id));
                }
            }
            let members: Vec<String> = members_set.into_iter().collect();
            if members.is_empty() {
                continue;
            }
            let mtag = format!("merge-{}", mg.id);
            let mut item = Map::new();
            item.insert("type".into(), Value::String(mg.mode.clone()));
            item.insert("tag".into(), Value::String(mtag.clone()));
            item.insert(
                "outbounds".into(),
                Value::Array(members.iter().cloned().map(Value::String).collect()),
            );
            if mg.mode == "urltest" {
                url_test_options(&mut item, data)?;
            } else {
                let sel_tag = format!("node-{}", mg.selected_id);
                if members.contains(&sel_tag) {
                    item.insert("default".into(), Value::String(sel_tag));
                }
            }
            out.push(Value::Object(item));
            tags.insert(mtag);
        }
    }

    let selector_group = data.groups.iter().find(|g| {
        g.id == chosen.group_id && {
            let opts = parse_obj(&g.options).unwrap_or_default();
            opts.get("groupIsSelector")
                .and_then(Value::as_bool)
                .or_else(|| opts.get("isSelector").and_then(Value::as_bool))
                .unwrap_or(false)
        }
    });
    let candidate_nodes: Vec<&Node> = if testing {
        nodes
            .iter()
            .copied()
            .filter(|n| n.id == test_node_id)
            .collect()
    } else {
        eligible
            .iter()
            .copied()
            .filter(|n| !beans.is_custom_cached(n.id))
            .collect()
    };
    if candidate_nodes.is_empty() {
        return Err("没有可用代理候选".to_string());
    }
    let selected = format!("node-{}", if testing { test_node_id } else { chosen.id });
    let default_node = if tags.contains(&selected) {
        selected
    } else {
        format!("node-{}", candidate_nodes[0].id)
    };
    if auto {
        let outs: Vec<Value> = candidate_nodes
            .iter()
            .map(|n| Value::String(format!("node-{}", n.id)))
            .collect();
        let mut item = Map::new();
        item.insert("type".into(), Value::String("urltest".to_string()));
        item.insert("tag".into(), Value::String("home-auto".to_string()));
        item.insert("outbounds".into(), Value::Array(outs));
        url_test_options(&mut item, data)?;
        out.push(Value::Object(item));
    }
    let mut proxy_outs: Vec<String> = Vec::new();
    if auto {
        proxy_outs.push("home-auto".to_string());
    }
    for &n in &candidate_nodes {
        if auto || selector_group.is_none() || selector_group.is_some_and(|g| n.group_id == g.id) {
            proxy_outs.push(format!("node-{}", n.id));
        }
    }
    out.push(json!({
        "type": "selector",
        "tag": "proxy",
        "outbounds": proxy_outs,
        "default": if auto { "home-auto" } else { default_node.as_str() },
    }));
    tags.insert("proxy".to_string());

    let mut rules: Vec<Value> = Vec::new();
    if !testing {
        if data.bool_setting("sniff", None) {
            rules.push(json!({ "network": "udp", "action": "sniff" }));
            rules.push(json!({
                "type": "logical",
                "mode": "and",
                "rules": [
                    { "network": "tcp" },
                    {
                        "port": [22, 25, 110, 143, 465, 587, 993, 995, 3306, 5432, 6379],
                        "invert": true
                    }
                ],
                "action": "sniff",
                "timeout": "100ms"
            }));
        }
        rules.push(json!({ "protocol": "dns", "action": "hijack-dns" }));
        if data.bool_setting("resolveDestination", None) {
            rules.push(json!({ "action": "resolve", "server": "dns-direct" }));
        }
        if data.bool_setting("blockWebRtc", None) {
            rules.push(json!({
                "ip_cidr": ["127.0.0.0/8", "::1/128"],
                "action": "route",
                "outbound": "direct",
            }));
            if !data.bool_setting("sniff", None) {
                rules.push(json!({
                    "network": "udp",
                    "action": "sniff",
                    "sniffer": ["stun"],
                }));
            }
            rules.push(json!({ "protocol": ["stun"], "action": "reject" }));
            rules.push(json!({ "network": "udp", "port": [3478, 5349, 19302], "action": "reject" }));
            rules.push(json!({ "domain_regex": ["^(stun|turn)\\."], "action": "reject" }));
        }
        if data.bool_setting("bypassLanInCore", None) {
            rules.push(json!({ "ip_is_private": true, "action": "route", "outbound": "direct" }));
        }
    }

    let mut dns_rules: Vec<Value> = Vec::new();
    let mut priority_rules: Vec<Value> = Vec::new();
    let mut ordinary_rules: Vec<Value> = Vec::new();
    let mut priority_dns_rules: Vec<Value> = Vec::new();
    let mut ordinary_dns_rules: Vec<Value> = Vec::new();
    let mut route_dns_servers: IndexMap<String, Value> = IndexMap::new();

    let mut route_dns_rule = |rule: &Map<String, Value>| -> Result<Option<Value>, String> {
        if !data.bool_setting("enableDnsRouting", None) {
            return Ok(None);
        }
        let action = rule
            .get("action")
            .and_then(Value::as_str)
            .unwrap_or("route");
        let dest = match action {
            "reject" => "block",
            "route" => match rule
                .get("outbound")
                .and_then(Value::as_str)
                .filter(|s| !s.trim().is_empty())
            {
                Some(d) => d,
                None => return Ok(None),
            },
            _ => return Ok(None),
        };
        let allowed = [
            "domain",
            "domain_suffix",
            "domain_keyword",
            "domain_regex",
            "package_name",
            "rule_set",
            "action",
            "outbound",
        ];
        if rule.keys().any(|k| !allowed.contains(&k.as_str())) {
            return Ok(None);
        }
        if let Some(Value::Array(refs)) = rule.get("rule_set") {
            if !refs.is_empty()
                && refs
                    .iter()
                    .all(|r| r.as_str().is_some_and(|s| s.starts_with("geoip:")))
            {
                return Ok(None);
            }
        }
        let mut m = Map::new();
        for key in [
            "domain",
            "domain_suffix",
            "domain_keyword",
            "domain_regex",
            "package_name",
        ] {
            if let Some(v) = rule.get(key) {
                m.insert(key.to_string(), v.clone());
            }
        }
        if let Some(Value::Array(refs)) = rule.get("rule_set") {
            let domains: Vec<Value> = refs
                .iter()
                .filter(|r| !r.as_str().is_some_and(|s| s.starts_with("geoip:")))
                .cloned()
                .collect();
            if !domains.is_empty() {
                m.insert("rule_set".into(), Value::Array(domains));
            }
        }
        if m.is_empty() {
            return Ok(None);
        }
        if dest == "block" {
            m.insert("action".into(), Value::String("reject".to_string()));
            return Ok(Some(Value::Object(m)));
        }
        let server = if dest == "direct" {
            "dns-direct".to_string()
        } else {
            let tag = format!("dns-route-{dest}");
            if !route_dns_servers.contains_key(&tag) {
                let srv = dns_server(data.setting("dnsRemote"), &tag, dest)?;
                route_dns_servers.insert(tag.clone(), srv);
            }
            tag
        };
        m.insert("action".into(), Value::String("route".to_string()));
        m.insert("server".into(), Value::String(server));
        Ok(Some(Value::Object(m)))
    };

    let mut sets: IndexMap<String, Value> = IndexMap::new();
    let resolve_target = |value: &str, tags_set: &HashSet<String>| -> Result<String, String> {
        let resolved = if matches!(value, "proxy" | "direct" | "block") {
            value.to_string()
        } else if let Some(rest) = value.strip_prefix("node:") {
            format!("node-{rest}")
        } else if let Some(rest) = value.strip_prefix("group:") {
            format!("group-{rest}")
        } else if let Some(rest) = value.strip_prefix("merge:") {
            format!("merge-{rest}")
        } else {
            return Err(format!("未知规则目标 {value}"));
        };
        if resolved != "block" && !tags_set.contains(&resolved) {
            return Err(format!("规则引用不存在的目标 {value}"));
        }
        Ok(resolved)
    };
    let mut smart_auto_urltest_by_members: HashMap<Vec<String>, String> = HashMap::new();
    let resolve_smart_dest = |service: &str,
                              choice: &str,
                              data: &AppData,
                              candidate_nodes: &[&Node],
                              sub_groups: &HashSet<i64>,
                              eligible_by_group: &HashMap<i64, Vec<&Node>>,
                              beans: &BeanCache<'_>,
                              out: &mut Vec<Value>,
                              tags: &mut HashSet<String>,
                              auto_dedup: &mut HashMap<Vec<String>, String>|
     -> Result<Option<String>, String> {
        if choice == "auto" {
            let members: Vec<String> = candidate_nodes
                .iter()
                .copied()
                .filter(|n| {
                    sub_groups.contains(&n.group_id)
                        && chain_index
                            .as_ref()
                            .is_none_or(|ci| ci.chain_unavailable_reason(n).is_none())
                })
                .map(|n| format!("node-{}", n.id))
                .collect();
            if members.is_empty() {
                return Ok(None);
            }
            if let Some(existing_tag) = auto_dedup.get(&members) {
                return Ok(Some(existing_tag.clone()));
            }
            let canonical_service = smart_policy_keys(data)
                .into_iter()
                .find(|k| smart_target(data, k) == "auto")
                .unwrap_or_else(|| service.to_string());
            let tag = format!("smart-{canonical_service}");
            if !tags.contains(&tag) {
                let mut ut = Map::new();
                ut.insert("type".into(), Value::String("urltest".to_string()));
                ut.insert("tag".into(), Value::String(tag.clone()));
                ut.insert(
                    "outbounds".into(),
                    Value::Array(members.iter().cloned().map(Value::String).collect()),
                );
                url_test_options(&mut ut, data)?;
                out.push(Value::Object(ut));
                tags.insert(tag.clone());
            }
            auto_dedup.insert(members, tag.clone());
            Ok(Some(tag))
        } else if let Some(rest) = choice.strip_prefix("group:") {
            let Ok(gid) = rest.parse::<i64>() else {
                return Ok(None);
            };
            if gid <= 0 {
                return Ok(None);
            }
            let members: Vec<String> = eligible_by_group
                .get(&gid)
                .map(|list| {
                    list.iter()
                        .filter(|n| {
                            chain_index
                                .as_ref()
                                .is_none_or(|ci| ci.chain_unavailable_reason(n).is_none())
                                && !beans.is_custom_cached(n.id)
                        })
                        .map(|n| format!("node-{}", n.id))
                        .collect()
                })
                .unwrap_or_default();
            if members.is_empty() {
                return Ok(None);
            }
            let tag = format!("smart-group-{gid}");
            if !tags.contains(&tag) {
                let mut ut = Map::new();
                ut.insert("type".into(), Value::String("urltest".to_string()));
                ut.insert("tag".into(), Value::String(tag.clone()));
                ut.insert(
                    "outbounds".into(),
                    Value::Array(members.into_iter().map(Value::String).collect()),
                );
                url_test_options(&mut ut, data)?;
                out.push(Value::Object(ut));
                tags.insert(tag.clone());
            }
            Ok(Some(tag))
        } else {
            if let Some(rest) = choice.strip_prefix("node:") {
                let target_id = rest.parse::<i64>().ok();
                if !target_id.is_some_and(|tid| {
                    candidate_nodes
                        .iter()
                        .any(|n| {
                            n.id == tid
                                && chain_index
                                    .as_ref()
                                    .is_none_or(|ci| ci.chain_unavailable_reason(n).is_none())
                        })
                }) {
                    return Ok(None);
                }
            } else if let Some(rest) = choice.strip_prefix("merge:") {
                let has_usable = rest
                    .parse::<i64>()
                    .ok()
                    .and_then(|mid| data.merges.iter().find(|mg| mg.id == mid))
                    .is_some_and(|mg| {
                        let mg_node_ids: HashSet<i64> = mg.node_ids.iter().copied().collect();
                        let mg_group_ids: HashSet<i64> = mg.group_ids.iter().copied().collect();
                        candidate_nodes.iter().any(|n| {
                            (mg_node_ids.contains(&n.id) || mg_group_ids.contains(&n.group_id))
                                && chain_index
                                    .as_ref()
                                    .is_none_or(|ci| ci.chain_unavailable_reason(n).is_none())
                        })
                    });
                if !has_usable {
                    return Ok(None);
                }
            }
            Ok(resolve_target(choice, tags).ok())
        }
    };

    let code_re = Regex::new(r"^[a-zA-Z0-9_-]+$").unwrap();
    if !testing && mode == "rule" {
        let mut enabled_rules: Vec<_> = data.rules.iter().filter(|r| r.enabled).collect();
        enabled_rules.sort_by_key(|r| r.order);
        for r in enabled_rules {
            let mut dest = match resolve_target(&r.outbound, &tags) {
                Ok(d) => d,
                Err(e) => {
                    let known_empty_merge = r
                        .outbound
                        .strip_prefix("merge:")
                        .and_then(|s| s.parse::<i64>().ok())
                        .is_some_and(|mid| data.merges.iter().any(|mg| mg.id == mid));
                    if known_empty_merge {
                        continue;
                    }
                    return Err(e);
                }
            };
            let mut rule = parse_obj(&r.advanced)?;
            normalize_advanced(&mut rule)?;
            let custom_rule = rule
                .shift_remove("customRule")
                .and_then(|v| v.as_object().cloned());
            if rule.contains_key("outbound") {
                return Err("高级规则 outbound 必须使用统一目标".to_string());
            }
            let mut domains: Vec<String> = Vec::new();
            let mut suffixes: Vec<String> = Vec::new();
            let mut keywords: Vec<String> = Vec::new();
            let mut regexes: Vec<String> = Vec::new();
            let mut set_tags: Vec<String> = rule
                .get("rule_set")
                .and_then(Value::as_array)
                .map(|a| {
                    a.iter()
                        .filter_map(Value::as_str)
                        .map(str::to_string)
                        .collect()
                })
                .unwrap_or_default();
            for value in &set_tags {
                if value.starts_with("geosite:") || value.starts_with("geoip:") {
                    let (kind, code) = value.split_once(':').unwrap();
                    if !code_re.is_match(code) {
                        return Err("规则集名称无效".to_string());
                    }
                    sets.insert(
                        value.clone(),
                        json!({
                            "type": "local",
                            "tag": value,
                            "format": "binary",
                            "path": format!("{kind}:{code}"),
                        }),
                    );
                }
            }
            for line in r.domains.lines() {
                for piece in line.split(',') {
                    let value = piece.trim();
                    if value.is_empty() {
                        continue;
                    }
                    if value.starts_with("geosite:") || value.starts_with("geoip:") {
                        let (kind, code) = value.split_once(':').unwrap();
                        if !code_re.is_match(code) {
                            return Err("规则集名称无效".to_string());
                        }
                        sets.insert(
                            value.to_string(),
                            json!({
                                "type": "local",
                                "tag": value,
                                "format": "binary",
                                "path": format!("{kind}:{code}"),
                            }),
                        );
                        set_tags.push(value.to_string());
                    } else if let Some(rest) = value.strip_prefix("full:") {
                        domains.push(rest.to_string());
                    } else if let Some(rest) = value.strip_prefix("regexp:") {
                        regexes.push(rest.to_string());
                    } else if let Some(rest) = value.strip_prefix("keyword:") {
                        keywords.push(rest.to_string());
                    } else {
                        let s = value.strip_prefix("domain:").unwrap_or(value);
                        let s = s.strip_prefix("+.").unwrap_or(s);
                        suffixes.push(s.to_string());
                    }
                }
            }
            if !domains.is_empty() {
                rule.insert("domain".into(), json!(domains));
            }
            if !suffixes.is_empty() {
                rule.insert("domain_suffix".into(), json!(suffixes));
            }
            if !keywords.is_empty() {
                rule.insert("domain_keyword".into(), json!(keywords));
            }
            if !regexes.is_empty() {
                rule.insert("domain_regex".into(), json!(regexes));
            }
            if !set_tags.is_empty() {
                let uniq: IndexSet<String> = set_tags.into_iter().collect();
                rule.insert(
                    "rule_set".into(),
                    Value::Array(uniq.into_iter().map(Value::String).collect()),
                );
            }
            let split_ws = |s: &str| -> Vec<String> {
                s.split(|c: char| c.is_whitespace() || c == ',')
                    .filter(|t| !t.is_empty())
                    .map(str::to_string)
                    .collect()
            };
            let pkgs = split_ws(&r.packages);
            if !pkgs.is_empty() {
                rule.insert("package_name".into(), json!(pkgs));
            }
            let cidrs = split_ws(&r.ip_cidrs);
            if !cidrs.is_empty() {
                rule.insert("ip_cidr".into(), json!(cidrs));
            }
            if rule.is_empty() && custom_rule.is_none() {
                return Err(format!("规则 {} 没有匹配条件", r.name));
            }
            if !testing
                && mode == "rule"
                && r.prioritize
                && r.name == "中国 Play 服务"
                && r.outbound == "proxy"
                && r.domains.trim() == "googleapis.cn"
                && r.packages.trim().is_empty()
                && r.ip_cidrs.trim().is_empty()
                && matches!(r.advanced.trim(), "" | "{}")
            {
                let google_choice = smart_target(data, "google");
                if google_choice != "off" {
                    if let Some(google_dest) = resolve_smart_dest(
                        "google",
                        &google_choice,
                        data,
                        &candidate_nodes,
                        &sub_groups,
                        &eligible_by_group,
                        &beans,
                        &mut out,
                        &mut tags,
                        &mut smart_auto_urltest_by_members,
                    )? {
                        dest = google_dest;
                    }
                }
            }
            if dest == "block" {
                rule.insert("action".into(), Value::String("reject".to_string()));
            } else if rule
                .get("action")
                .and_then(Value::as_str)
                .unwrap_or("route")
                == "route"
            {
                rule.insert("action".into(), Value::String("route".to_string()));
                rule.insert("outbound".into(), Value::String(dest));
            }
            if let Some(cr) = custom_rule {
                merge_json(&mut rule, &cr);
            }
            let dns_r = route_dns_rule(&rule)?;
            if r.prioritize {
                priority_rules.push(Value::Object(rule));
                if let Some(dr) = dns_r {
                    priority_dns_rules.push(dr);
                }
            } else {
                ordinary_rules.push(Value::Object(rule));
                if let Some(dr) = dns_r {
                    ordinary_dns_rules.push(dr);
                }
            }
        }
    }

    rules.extend(priority_rules);
    dns_rules.extend(priority_dns_rules.iter().cloned());

    if !testing && mode == "rule" {
        for service in smart_policy_keys(data) {
            let choice = smart_target(data, &service);
            if choice == "off" {
                continue;
            }
            let Some(dest) = resolve_smart_dest(
                &service,
                &choice,
                data,
                &candidate_nodes,
                &sub_groups,
                &eligible_by_group,
                &beans,
                &mut out,
                &mut tags,
                &mut smart_auto_urltest_by_members,
            )? else {
                continue;
            };

            let mut add_smart = |mut rule: Map<String, Value>| -> Result<(), String> {
                if dest == "block" {
                    rule.insert("action".into(), Value::String("reject".to_string()));
                } else {
                    rule.insert("action".into(), Value::String("route".to_string()));
                    rule.insert("outbound".into(), Value::String(dest.clone()));
                }
                if let Some(dr) = route_dns_rule(&rule)? {
                    dns_rules.push(dr);
                }
                rules.push(Value::Object(rule));
                Ok(())
            };

            let packages: Vec<String> = effective_smart_packages(data, &service, installed_packages)
                .into_iter()
                .collect();
            if !packages.is_empty() {
                if !packages.iter().all(|p| is_valid_package_name(p)) {
                    return Err("自定义应用包名无效".to_string());
                }
                let mut app_rule = Map::new();
                app_rule.insert("package_name".into(), json!(packages));
                add_smart(app_rule)?;
            }

            let smart_url = data.setting(&format!("smartUrl.{service}"));
            let format = rule_set_format(smart_url);
            if !format.is_empty() {
                let tag = format!("smart-set-{service}");
                let body = data.setting(&format!("smartRules.{service}"));
                let set = if format == "source" && !body.trim().is_empty() {
                    let body_obj = parse_obj(body)?;
                    let rs = body_obj
                        .get("rules")
                        .cloned()
                        .ok_or_else(|| "规则集 JSON 缺少 rules".to_string())?;
                    json!({ "type": "inline", "tag": tag, "rules": rs })
                } else {
                    let base_url = smart_url.split('#').next().unwrap_or(smart_url);
                    let updated = data.setting_or(&format!("smartUpdated.{service}"), "0");
                    let url = format!("{base_url}#zanebox-update={updated}");
                    let interval = match data.setting("rulesUpdateInterval") {
                        "off" => "876000h",
                        "3d" => "72h",
                        "7d" => "168h",
                        other => other,
                    };
                    json!({
                        "type": "remote",
                        "tag": tag,
                        "format": format,
                        "url": url,
                        "download_detour": "direct",
                        "update_interval": interval,
                    })
                };
                sets.insert(tag.clone(), set);
                let mut set_rule = Map::new();
                set_rule.insert("rule_set".into(), json!([tag]));
                add_smart(set_rule)?;
                continue;
            }

            let mut grouped: IndexMap<&'static str, IndexMap<&'static str, IndexSet<String>>> =
                IndexMap::new();
            let raw_rules = data.setting_or(&format!("smartRules.{service}"), "");
            let push = |bucket: &mut IndexMap<&'static str, IndexSet<String>>,
                        k: &'static str,
                        v: &str| {
                let trimmed = v.trim();
                if !trimmed.is_empty() {
                    bucket.entry(k).or_default().insert(trimmed.to_string());
                }
            };
            for line in raw_rules.lines() {
                match parse_smart_rule_line(line) {
                    SmartRuleLine::Ignore | SmartRuleLine::Unsupported(_) => continue,
                    SmartRuleLine::Domain(v) => push(grouped.entry("domain").or_default(), "domain", v),
                    SmartRuleLine::DomainSuffix(v) => {
                        push(grouped.entry("domain").or_default(), "domain_suffix", v)
                    }
                    SmartRuleLine::DomainKeyword(v) => {
                        push(grouped.entry("domain").or_default(), "domain_keyword", v)
                    }
                    SmartRuleLine::IpCidr(v) => push(grouped.entry("ip").or_default(), "ip_cidr", v),
                    SmartRuleLine::PackageName(v) => {
                        push(grouped.entry("package").or_default(), "package_name", v)
                    }
                    SmartRuleLine::ProcessName(v) => {
                        push(grouped.entry("process").or_default(), "process_name", v)
                    }
                }
            }
            for (_, fields) in grouped {
                let mut g_rule = Map::new();
                for (k, values) in fields {
                    if !values.is_empty() {
                        g_rule.insert(
                            k.to_string(),
                            Value::Array(values.into_iter().map(Value::String).collect()),
                        );
                    }
                }
                if !g_rule.is_empty() {
                    add_smart(g_rule)?;
                }
            }
        }
    }

    rules.extend(ordinary_rules);
    dns_rules.extend(ordinary_dns_rules);

    let final_tag = if testing {
        default_node.clone()
    } else if mode == "direct" {
        "direct".to_string()
    } else {
        "proxy".to_string()
    };

    let rules_text = Value::Array(rules.clone()).to_string();
    let find_process = !testing
        && (data.bool_setting("statsEnabled", None)
            || [
                "package_name",
                "process_name",
                "process_path",
                "process_path_regex",
            ]
            .iter()
            .any(|k| rules_text.contains(&format!("\"{k}\""))));

    let mut route = Map::new();
    route.insert("rules".into(), Value::Array(rules));
    route.insert("final".into(), Value::String(final_tag.clone()));
    route.insert("auto_detect_interface".into(), Value::Bool(true));
    route.insert("find_process".into(), Value::Bool(find_process));
    route.insert(
        "default_domain_resolver".into(),
        Value::String("dns-direct".to_string()),
    );
    if data.bool_setting("concurrentDial", None) {
        route.insert(
            "default_network_strategy".into(),
            Value::String("fallback".to_string()),
        );
    }
    let dom_strat = data.setting("domainStrategy");
    if !dom_strat.trim().is_empty() {
        if !matches!(
            dom_strat,
            "prefer_ipv4" | "prefer_ipv6" | "ipv4_only" | "ipv6_only"
        ) {
            return Err("域名解析策略无效".to_string());
        }
        route.insert(
            "default_domain_resolver".into(),
            json!({ "server": "dns-direct", "strategy": dom_strat }),
        );
    }
    let server_strategy = data.setting_or("dnsStrategyServer", data.setting_or("domainStrategy", ""));
    if !matches!(
        server_strategy,
        "" | "prefer_ipv4" | "prefer_ipv6" | "ipv4_only" | "ipv6_only"
    ) {
        return Err("节点服务器DNS策略无效".to_string());
    }
    if !server_strategy.trim().is_empty() {
        route.insert(
            "default_domain_resolver".into(),
            json!({ "server": "dns-direct", "strategy": server_strategy }),
        );
    }
    if !sets.is_empty() {
        route.insert(
            "rule_set".into(),
            Value::Array(sets.into_values().collect()),
        );
    }

    let mut dns_servers: Vec<Value> = vec![
        dns_server(data.setting("dnsDirect"), "dns-direct", "direct")?,
        dns_server(data.setting("dnsRemote"), "dns-remote", &final_tag)?,
    ];
    for (_, srv) in route_dns_servers {
        dns_servers.push(srv);
    }

    let hosts = parse_hosts(data.setting_or("dnsHosts", data.setting_or("hosts", "")))?;
    if !hosts.is_empty() {
        let host_keys: Vec<Value> = hosts.keys().cloned().map(Value::String).collect();
        dns_servers.push(json!({
            "type": "hosts",
            "tag": "dns-hosts",
            "predefined": Value::Object(hosts),
        }));
        let mut next_dns = vec![json!({
            "domain": host_keys,
            "action": "route",
            "server": "dns-hosts",
        })];
        next_dns.extend(dns_rules);
        dns_rules = next_dns;
    }

    let explicit_ipv6_mode = data
        .settings
        .get("ipv6Mode")
        .map(String::as_str)
        .filter(|s| matches!(*s, "ipv4_only" | "prefer_ipv4" | "prefer_ipv6" | "ipv6_only"));
    let explicit_dns_strategy = data
        .settings
        .get("dnsStrategy")
        .map(String::as_str)
        .filter(|s| matches!(*s, "ipv4_only" | "prefer_ipv4" | "prefer_ipv6" | "ipv6_only"));
    let ipv6 = match (explicit_dns_strategy, explicit_ipv6_mode) {
        (Some(s), _) => s != "ipv4_only",
        (None, Some(m)) => m != "ipv4_only",
        (None, None) => data.bool_setting("ipv6", Some(false)),
    };
    if fake_dns {
        let mut fake = Map::new();
        fake.insert("type".into(), Value::String("fakeip".to_string()));
        fake.insert("tag".into(), Value::String("dns-fake".to_string()));
        fake.insert(
            "inet4_range".into(),
            Value::String("198.18.0.0/15".to_string()),
        );
        if ipv6 {
            fake.insert("inet6_range".into(), Value::String("fc00::/18".to_string()));
        }
        dns_servers.push(Value::Object(fake));
        let mut fake_inbounds: Vec<Value> = Vec::new();
        if service_mode == "vpn" {
            fake_inbounds.push(Value::String("tun-in".to_string()));
        }
        if service_mode == "proxy" || !data.bool_setting("disableMixedInbound", None) {
            fake_inbounds.push(Value::String("mixed-in".to_string()));
        }
        if data.bool_setting("shareEnabled", None) {
            fake_inbounds.push(Value::String("share-in".to_string()));
        }
        let qtypes: Vec<Value> = if ipv6 {
            vec![Value::String("A".into()), Value::String("AAAA".into())]
        } else {
            vec![Value::String("A".into())]
        };
        let fake_rule = json!({
            "inbound": fake_inbounds,
            "query_type": qtypes,
            "action": "route",
            "server": "dns-fake",
        });
        let priority_strs: HashSet<String> =
            priority_dns_rules.iter().map(Value::to_string).collect();
        let mut ordered = Vec::new();
        for rule in dns_rules {
            let is_route = rule.get("action").and_then(Value::as_str) == Some("route");
            let server = rule.get("server").and_then(Value::as_str).unwrap_or("");
            let is_direct_package = server == "dns-direct" && rule.get("package_name").is_some();
            if is_route
                && server != "dns-hosts"
                && !is_direct_package
                && !priority_strs.contains(&rule.to_string())
            {
                if let Value::Object(mut addr) = rule.clone() {
                    addr.insert("server".into(), Value::String("dns-fake".to_string()));
                    addr.insert("inbound".into(), fake_rule["inbound"].clone());
                    addr.insert("query_type".into(), fake_rule["query_type"].clone());
                    addr.insert(
                        "strategy".into(),
                        Value::String(if server == "dns-direct" {
                            "direct".to_string()
                        } else {
                            "remote".to_string()
                        }),
                    );
                    ordered.push(Value::Object(addr));
                }
            }
            ordered.push(rule);
        }
        ordered.push(fake_rule);
        dns_rules = ordered;
    }

    let dns_strategy = data.setting_or(
        "dnsStrategy",
        explicit_ipv6_mode.unwrap_or(if ipv6 { "prefer_ipv4" } else { "ipv4_only" }),
    );
    if !matches!(
        dns_strategy,
        "" | "prefer_ipv4" | "prefer_ipv6" | "ipv4_only" | "ipv6_only"
    ) {
        return Err("DNS策略无效".to_string());
    }
    let direct_strategy = data.setting_or("dnsStrategyDirect", dns_strategy);
    let remote_strategy = data.setting_or("dnsStrategyRemote", dns_strategy);
    for s in [direct_strategy, remote_strategy] {
        if !matches!(
            s,
            "" | "prefer_ipv4" | "prefer_ipv6" | "ipv4_only" | "ipv6_only"
        ) {
            return Err("直连/远程DNS策略无效".to_string());
        }
    }

    let mut filtered_dns_rules: Vec<Value> = Vec::new();
    let push_family_filter = |dest: &mut Vec<Value>, match_obj: &Map<String, Value>, strat: &str| {
        if strat != "ipv4_only" && strat != "ipv6_only" {
            return;
        }
        let mut rej = match_obj.clone();
        for k in ["server", "action", "strategy"] {
            rej.shift_remove(k);
        }
        rej.insert(
            "query_type".into(),
            json!([if strat == "ipv4_only" { "AAAA" } else { "A" }]),
        );
        rej.insert("action".into(), Value::String("predefined".to_string()));
        rej.insert("rcode".into(), Value::String("NOERROR".to_string()));
        dest.push(Value::Object(rej));
    };

    let final_strategy = if final_tag == "direct" {
        direct_strategy
    } else {
        remote_strategy
    };
    let mut family_applied = false;
    for mut rule in dns_rules {
        if let Value::Object(ref mut obj) = rule {
            let srv = obj
                .get("server")
                .and_then(Value::as_str)
                .unwrap_or("")
                .to_string();
            if srv == "dns-direct" {
                push_family_filter(&mut filtered_dns_rules, obj, direct_strategy);
            }
            if srv.starts_with("dns-route-") || srv == "dns-remote" {
                push_family_filter(&mut filtered_dns_rules, obj, remote_strategy);
            }
            if srv == "dns-fake" {
                let strat = match obj.get("strategy").and_then(Value::as_str).unwrap_or("") {
                    "direct" => direct_strategy,
                    "remote" => remote_strategy,
                    _ => final_strategy,
                };
                push_family_filter(&mut filtered_dns_rules, obj, strat);
                family_applied = true;
            }
            obj.shift_remove("strategy");
        }
        filtered_dns_rules.push(rule);
    }
    if !family_applied {
        push_family_filter(&mut filtered_dns_rules, &Map::new(), final_strategy);
    }
    // Remove identical consecutive DNS rules produced by fakeip/family expansion while preserving precedence.
    let mut deduped_dns_rules: Vec<Value> = Vec::with_capacity(filtered_dns_rules.len());
    for rule in filtered_dns_rules {
        if deduped_dns_rules.last() != Some(&rule) {
            deduped_dns_rules.push(rule);
        }
    }

    let dns = json!({
        "servers": dns_servers,
        "reverse_mapping": true,
        "rules": deduped_dns_rules,
        "final": if final_tag == "direct" { "dns-direct" } else { "dns-remote" },
        "strategy": final_strategy,
    });

    let mut root = Map::new();
    root.insert("log".into(), json!({ "level": data.setting("logLevel") }));
    root.insert("outbounds".into(), Value::Array(out));
    root.insert("route".into(), Value::Object(route));
    root.insert("dns".into(), dns);

    let mut inbound: Vec<Value> = Vec::new();
    if !testing {
        let mut addresses = vec!["172.19.0.1/30".to_string()];
        if ipv6 {
            addresses.push("fdfe:dcba:9876::1/126".to_string());
        }
        if service_mode == "vpn" {
            let mtu = data
                .setting("mtu")
                .parse::<i32>()
                .map_err(|_| "MTU 无效".to_string())?;
            let mut tun = Map::new();
            tun.insert("type".into(), Value::String("tun".to_string()));
            tun.insert("tag".into(), Value::String("tun-in".to_string()));
            tun.insert("address".into(), json!(addresses));
            tun.insert("mtu".into(), Value::Number(mtu.into()));
            tun.insert("stack".into(), Value::String(data.setting("tunStack").to_string()));
            tun.insert("auto_route".into(), Value::Bool(true));
            tun.insert(
                "strict_route".into(),
                Value::Bool(data.bool_setting("strictRoute", None)),
            );
            if data.bool_setting("perAppEnabled", None) {
                let pkgs: IndexSet<String> = data
                    .setting("perAppPackages")
                    .split(|c: char| c.is_whitespace() || c == ',' || c == ';')
                    .filter(|s| !s.is_empty())
                    .map(str::to_string)
                    .collect();
                if pkgs.is_empty() {
                    return Err("应用分流列表为空".to_string());
                }
                if !pkgs.iter().all(|p| is_valid_package_name(p)) {
                    return Err("应用包名无效".to_string());
                }
                let app_mode = data.setting_or("perAppMode", "exclude");
                if !matches!(app_mode, "include" | "exclude") {
                    return Err("应用分流模式无效".to_string());
                }
                let key = if app_mode == "include" {
                    "include_package"
                } else {
                    "exclude_package"
                };
                tun.insert(
                    key.into(),
                    Value::Array(pkgs.into_iter().map(Value::String).collect()),
                );
            }
            if data.bool_setting("bypassLan", None) {
                let base = vec![
                    "10.0.0.0/8".to_string(),
                    "172.16.0.0/12".to_string(),
                    "192.168.0.0/16".to_string(),
                    "169.254.0.0/16".to_string(),
                    "fc00::/7".to_string(),
                    "fe80::/10".to_string(),
                ];
                let mut excluded = addresses.clone();
                if fake_dns && ipv6 {
                    excluded.push("fc00::/18".to_string());
                }
                let result = subtract_cidrs(&base, &excluded)?;
                tun.insert("route_exclude_address".into(), json!(result));
            }
            inbound.push(Value::Object(tun));
        }
        if service_mode == "proxy" || !data.bool_setting("disableMixedInbound", None) {
            inbound.push(json!({
                "type": "mixed",
                "tag": "mixed-in",
                "listen": if data.bool_setting("allowLan", None) { "0.0.0.0" } else { "127.0.0.1" },
                "listen_port": parse_port(data.setting("mixedPort"))?,
            }));
        }
        if data.bool_setting("shareEnabled", None) {
            inbound.push(json!({
                "type": "mixed",
                "tag": "share-in",
                "listen": "0.0.0.0",
                "listen_port": parse_port(data.setting("sharePort"))?,
            }));
        }
        if data.bool_setting("clashApi", None)
            || data.bool_setting("statsEnabled", None)
            || auto
            || dynamic_chains
        {
            let mut api = Map::new();
            api.insert(
                "external_controller".into(),
                Value::String(format!("127.0.0.1:{}", parse_port(data.setting("apiPort"))?)),
            );
            if purpose == Purpose::Main && !runtime_secret.trim().is_empty() {
                api.insert("secret".into(), Value::String(runtime_secret.to_string()));
            }
            root.insert(
                "experimental".into(),
                json!({ "clash_api": Value::Object(api) }),
            );
        }
        let exp = root
            .entry("experimental".to_string())
            .or_insert_with(|| Value::Object(Map::new()));
        if let Value::Object(exp_obj) = exp {
            exp_obj.insert(
                "cache_file".into(),
                json!({
                    "enabled": true,
                    "path": "../cache/cache.db",
                    "store_fakeip": true,
                }),
            );
        }
    }

    if !endpoints.is_empty() {
        root.insert("endpoints".into(), Value::Array(endpoints));
    }
    root.insert("inbounds".into(), Value::Array(inbound));
    apply_subscription_dns_options(&mut root, data, &source_node_ids)?;

    if !testing && !data.setting("globalCustomConfig").trim().is_empty() {
        let custom = parse_obj(data.setting("globalCustomConfig"))?;
        merge_json(&mut root, &custom);
    }
    if chosen.metadata.contains("customConfig") || chosen.metadata.contains("\\u") {
        let chosen_meta = parse_obj(&chosen.metadata)?;
        if let Some(Value::Object(custom)) = chosen_meta.get("customConfig") {
            merge_json(&mut root, custom);
        }
    }

    if purpose == Purpose::Main {
        prune_unused_stateful_and_orphan_outbounds(&mut root, data, &dynamic_chain_tags);
    }

    if purpose == Purpose::Main && !dynamic_chain_tags.is_empty() {
        mark_managed_urltests(&mut root, &dynamic_chain_tags);
    }

    sanitize_runtime(root, data, purpose, runtime_secret)
}

/// Drops unreachable stateful outbounds/endpoints (`wireguard`, `anytls`) and orphan `merge-*`
/// groups (plus any unselected wrappers detouring through them) in `Purpose::Main`, so idle
/// nodes/groups never spin up gVisor stacks, worker pools, 30s cleanup tickers, or URLTest loops.
fn prune_unused_stateful_and_orphan_outbounds(
    root: &mut Map<String, Value>,
    data: &AppData,
    dynamic_chain_tags: &HashSet<String>,
) {
    use std::collections::VecDeque;

    let mut smart_referenced_merges: HashSet<String> = HashSet::new();
    if data.setting("routeMode") == "rule" {
        for service in smart_policy_keys(data) {
            let target = smart_target(data, &service);
            if let Some(rest) = target.strip_prefix("merge:") {
                smart_referenced_merges.insert(format!("merge-{rest}"));
            }
        }
    }

    let mut prunable_tags: HashSet<String> = HashSet::new();
    if let Some(eps) = root.get("endpoints").and_then(Value::as_array) {
        for obj in eps.iter().filter_map(Value::as_object) {
            if obj.get("type").and_then(Value::as_str) == Some("wireguard") {
                if let Some(tag) = obj.get("tag").and_then(Value::as_str) {
                    prunable_tags.insert(tag.to_string());
                }
            }
        }
    }
    if let Some(outs) = root.get("outbounds").and_then(Value::as_array) {
        for obj in outs.iter().filter_map(Value::as_object) {
            let kind = obj.get("type").and_then(Value::as_str).unwrap_or("");
            let tag = obj.get("tag").and_then(Value::as_str).unwrap_or("");
            if tag.is_empty() {
                continue;
            }
            if kind == "anytls" || (tag.starts_with("merge-") && !smart_referenced_merges.contains(tag)) {
                prunable_tags.insert(tag.to_string());
            }
        }
    }
    if prunable_tags.is_empty() {
        return;
    }

    struct NodeMeta {
        kind: String,
        default: Option<String>,
        detour: Option<String>,
        outbounds: Vec<String>,
    }

    let mut graph: HashMap<String, NodeMeta> = HashMap::new();
    for section in ["outbounds", "endpoints"] {
        if let Some(Value::Array(arr)) = root.get(section) {
            for item in arr {
                if let Some(obj) = item.as_object() {
                    if let Some(tag) = obj.get("tag").and_then(Value::as_str) {
                        let kind = obj
                            .get("type")
                            .and_then(Value::as_str)
                            .unwrap_or("")
                            .to_string();
                        let default = obj
                            .get("default")
                            .and_then(Value::as_str)
                            .filter(|s| !s.trim().is_empty())
                            .map(str::to_string);
                        let detour = obj
                            .get("detour")
                            .and_then(Value::as_str)
                            .filter(|s| !s.trim().is_empty())
                            .map(str::to_string);
                        let outbounds = obj
                            .get("outbounds")
                            .and_then(Value::as_array)
                            .map(|a| {
                                a.iter()
                                    .filter_map(Value::as_str)
                                    .map(str::to_string)
                                    .collect()
                            })
                            .unwrap_or_default();
                        graph.insert(
                            tag.to_string(),
                            NodeMeta {
                                kind,
                                default,
                                detour,
                                outbounds,
                            },
                        );
                    }
                }
            }
        }
    }

    fn collect_rule_outbounds(rule: &Value, queue: &mut VecDeque<String>) {
        let Some(obj) = rule.as_object() else {
            return;
        };
        if let Some(out) = obj
            .get("outbound")
            .and_then(Value::as_str)
            .filter(|s| !s.trim().is_empty())
        {
            queue.push_back(out.to_string());
        }
        if let Some(Value::Array(sub)) = obj.get("rules") {
            for item in sub {
                collect_rule_outbounds(item, queue);
            }
        }
    }

    let mut queue: VecDeque<String> = VecDeque::new();
    for mtag in &smart_referenced_merges {
        if graph.contains_key(mtag) {
            queue.push_back(mtag.clone());
        }
    }
    if let Some(route) = root.get("route").and_then(Value::as_object) {
        if let Some(final_tag) = route
            .get("final")
            .and_then(Value::as_str)
            .filter(|s| !s.trim().is_empty())
        {
            queue.push_back(final_tag.to_string());
        }
        if let Some(Value::Array(rules)) = route.get("rules") {
            for r in rules {
                collect_rule_outbounds(r, &mut queue);
            }
        }
        if let Some(Value::Array(rule_sets)) = route.get("rule_set") {
            for rs in rule_sets {
                if let Some(detour) = rs
                    .get("download_detour")
                    .and_then(Value::as_str)
                    .filter(|s| !s.trim().is_empty())
                {
                    queue.push_back(detour.to_string());
                }
            }
        }
    }
    if let Some(Value::Array(servers)) = root.get("dns").and_then(|d| d.get("servers")) {
        for srv in servers {
            if let Some(detour) = srv
                .get("detour")
                .and_then(Value::as_str)
                .filter(|s| !s.trim().is_empty())
            {
                queue.push_back(detour.to_string());
            }
        }
    }
    if let Some(detour) = root
        .get("ntp")
        .and_then(|n| n.get("detour"))
        .and_then(Value::as_str)
        .filter(|s| !s.trim().is_empty())
    {
        queue.push_back(detour.to_string());
    }
    if let Some(detour) = root
        .get("experimental")
        .and_then(|e| e.get("clash_api"))
        .and_then(|c| c.get("external_ui_download_detour"))
        .and_then(Value::as_str)
        .filter(|s| !s.trim().is_empty())
    {
        queue.push_back(detour.to_string());
    }
    if let Some(Value::Array(services)) = root.get("services") {
        for svc in services {
            if let Some(detour) = svc
                .get("detour")
                .and_then(Value::as_str)
                .filter(|s| !s.trim().is_empty())
            {
                queue.push_back(detour.to_string());
            }
        }
    }

    let mut active_required: HashSet<String> = HashSet::new();
    while let Some(tag) = queue.pop_front() {
        if !active_required.insert(tag.clone()) {
            continue;
        }
        let Some(meta) = graph.get(&tag) else {
            continue;
        };
        if let Some(ref detour) = meta.detour {
            queue.push_back(detour.clone());
        }
        if meta.kind == "selector" && !dynamic_chain_tags.contains(&tag) {
            if let Some(def) = meta
                .default
                .as_ref()
                .or_else(|| meta.outbounds.first())
            {
                queue.push_back(def.clone());
            }
        } else {
            for member in &meta.outbounds {
                queue.push_back(member.clone());
            }
        }
    }

    let mut dropped: HashSet<String> = prunable_tags
        .into_iter()
        .filter(|tag| !active_required.contains(tag))
        .collect();
    if dropped.is_empty() {
        return;
    }

    // Transitively drop unselected outbounds/groups whose detour or entire member list depended on a pruned WireGuard endpoint.
    loop {
        let mut changed = false;
        for (tag, meta) in &graph {
            if dropped.contains(tag) || tag == "proxy" || active_required.contains(tag) {
                continue;
            }
            if meta.detour.as_ref().is_some_and(|d| dropped.contains(d)) {
                dropped.insert(tag.clone());
                changed = true;
                continue;
            }
            if matches!(meta.kind.as_str(), "selector" | "urltest") && !meta.outbounds.is_empty() {
                let remaining = meta
                    .outbounds
                    .iter()
                    .filter(|m| !dropped.contains(*m))
                    .count();
                if remaining == 0 {
                    dropped.insert(tag.clone());
                    changed = true;
                }
            }
        }
        if !changed {
            break;
        }
    }

    if let Some(Value::Array(eps)) = root.get_mut("endpoints") {
        eps.retain(|item| {
            item.get("tag")
                .and_then(Value::as_str)
                .is_none_or(|tag| !dropped.contains(tag))
        });
        if eps.is_empty() {
            root.shift_remove("endpoints");
        }
    }

    if let Some(Value::Array(outs)) = root.get_mut("outbounds") {
        outs.retain(|item| {
            item.get("tag")
                .and_then(Value::as_str)
                .is_none_or(|tag| !dropped.contains(tag))
        });
        for item in outs.iter_mut() {
            let Some(obj) = item.as_object_mut() else {
                continue;
            };
            let tag = obj
                .get("tag")
                .and_then(Value::as_str)
                .unwrap_or("")
                .to_string();
            if let Some(Value::Array(members)) = obj.get_mut("outbounds") {
                members.retain(|m| {
                    m.as_str().is_none_or(|s| !dropped.contains(s))
                });
                if members.is_empty() && tag == "proxy" {
                    members.push(Value::String("direct".to_string()));
                }
                let first_member = members
                    .first()
                    .and_then(Value::as_str)
                    .map(str::to_string);
                if let Some(def) = obj.get("default").and_then(Value::as_str).map(str::to_string) {
                    if dropped.contains(&def) {
                        if let Some(replacement) = first_member {
                            obj.insert("default".into(), Value::String(replacement));
                        } else {
                            obj.shift_remove("default");
                        }
                    }
                }
            }
        }
    }
}

fn mark_managed_urltests(root: &mut Map<String, Value>, dynamic_chain_tags: &HashSet<String>) {
    let mut graph: HashMap<String, (Vec<String>, Option<String>)> = HashMap::new();
    for section in ["outbounds", "endpoints"] {
        if let Some(Value::Array(arr)) = root.get(section) {
            for item in arr {
                if let Some(obj) = item.as_object() {
                    if let Some(tag) = obj.get("tag").and_then(Value::as_str) {
                        let members = obj
                            .get("outbounds")
                            .and_then(Value::as_array)
                            .map(|a| {
                                a.iter()
                                    .filter_map(Value::as_str)
                                    .map(str::to_string)
                                    .collect()
                            })
                            .unwrap_or_default();
                        let detour = obj
                            .get("detour")
                            .and_then(Value::as_str)
                            .filter(|s| !s.trim().is_empty())
                            .map(str::to_string);
                        graph.insert(tag.to_string(), (members, detour));
                    }
                }
            }
        }
    }
    let mut memo: HashMap<String, bool> = HashMap::new();
    fn uses_dyn(
        tag: &str,
        dyn_tags: &HashSet<String>,
        graph: &HashMap<String, (Vec<String>, Option<String>)>,
        memo: &mut HashMap<String, bool>,
        active: &mut HashSet<String>,
    ) -> bool {
        if dyn_tags.contains(tag) {
            return true;
        }
        if let Some(&v) = memo.get(tag) {
            return v;
        }
        if !active.insert(tag.to_string()) {
            return false;
        }
        let res = if let Some((members, detour)) = graph.get(tag) {
            members
                .iter()
                .any(|m| uses_dyn(m, dyn_tags, graph, memo, active))
                || detour
                    .as_deref()
                    .is_some_and(|d| uses_dyn(d, dyn_tags, graph, memo, active))
        } else {
            false
        };
        active.remove(tag);
        memo.insert(tag.to_string(), res);
        res
    }

    if let Some(Value::Array(arr)) = root.get_mut("outbounds") {
        for item in arr.iter_mut() {
            if let Some(obj) = item.as_object_mut() {
                if obj.get("type").and_then(Value::as_str) == Some("urltest") {
                    if let Some(tag) = obj.get("tag").and_then(Value::as_str).map(str::to_string) {
                        let mut active = HashSet::new();
                        if uses_dyn(&tag, dynamic_chain_tags, &graph, &mut memo, &mut active) {
                            obj.insert("managed_test".into(), Value::Bool(true));
                        }
                    }
                }
            }
        }
    }
}

fn custom_config(
    input: &Map<String, Value>,
    data: &AppData,
    purpose: Purpose,
    secret: &str,
) -> Result<String, String> {
    let mut root = input.clone();
    if data.setting("serviceMode") == "proxy" {
        if let Some(Value::Array(inbounds)) = root.get("inbounds") {
            if inbounds
                .iter()
                .any(|i| i.get("type").and_then(Value::as_str) == Some("tun"))
            {
                return Err("自定义配置包含TUN，不能使用本地代理模式".to_string());
            }
        }
    }
    let mut experimental = root
        .get("experimental")
        .and_then(Value::as_object)
        .cloned()
        .unwrap_or_default();
    if purpose == Purpose::Test {
        root.insert("inbounds".into(), Value::Array(Vec::new()));
        experimental.shift_remove("clash_api");
        experimental.shift_remove("cache_file");
    } else if purpose == Purpose::Export {
        if let Some(Value::Object(api)) = experimental.get_mut("clash_api") {
            api.shift_remove("secret");
        }
    } else if data.bool_setting("statsEnabled", None)
        || data.bool_setting("clashApi", None)
        || experimental.contains_key("clash_api")
    {
        let mut runtime_api = experimental
            .get("clash_api")
            .and_then(Value::as_object)
            .cloned()
            .unwrap_or_default();
        runtime_api.insert(
            "external_controller".into(),
            Value::String(format!("127.0.0.1:{}", parse_port(data.setting("apiPort"))?)),
        );
        runtime_api.shift_remove("secret");
        if !secret.trim().is_empty() {
            runtime_api.insert("secret".into(), Value::String(secret.to_string()));
        }
        experimental.insert("clash_api".into(), Value::Object(runtime_api));
    }
    if !experimental.is_empty() {
        root.insert("experimental".into(), Value::Object(experimental));
    } else {
        root.shift_remove("experimental");
    }
    sanitize_runtime(root, data, purpose, secret)
}

fn migrate_dns_rules(arr: &[Value]) -> Vec<Value> {
    let mut result = Vec::with_capacity(arr.len());
    for item in arr {
        let Some(mut obj) = item.as_object().cloned() else {
            result.push(item.clone());
            continue;
        };
        if let Some(Value::Array(sub)) = obj.get("rules").cloned() {
            obj.insert("rules".into(), Value::Array(migrate_dns_rules(&sub)));
        }
        let strategy = obj
            .shift_remove("strategy")
            .and_then(|v| v.as_str().map(str::to_string))
            .unwrap_or_default();
        if (strategy == "ipv4_only" || strategy == "ipv6_only")
            && obj.get("type").and_then(Value::as_str) != Some("logical")
        {
            let mut filter = obj.clone();
            for k in [
                "server",
                "action",
                "disable_cache",
                "rewrite_ttl",
                "client_subnet",
            ] {
                filter.shift_remove(k);
            }
            filter.insert(
                "query_type".into(),
                json!([if strategy == "ipv4_only" { "AAAA" } else { "A" }]),
            );
            filter.insert("action".into(), Value::String("predefined".to_string()));
            filter.insert("rcode".into(), Value::String("NOERROR".to_string()));
            result.push(Value::Object(filter));
        }
        result.push(Value::Object(obj));
    }
    result
}

fn sanitize_runtime(
    mut root: Map<String, Value>,
    data: &AppData,
    purpose: Purpose,
    secret: &str,
) -> Result<String, String> {
    {
        let exp = root
            .entry("experimental".to_string())
            .or_insert_with(|| Value::Object(Map::new()));
        if let Value::Object(exp_obj) = exp {
            exp_obj.insert(
                "unified_delay".into(),
                Value::Bool(data.bool_setting("unifiedDelay", None)),
            );
        }
    }
    {
        let route = root
            .entry("route".to_string())
            .or_insert_with(|| Value::Object(Map::new()));
        if let Value::Object(route_obj) = route {
            route_obj.insert(
                "tcp_concurrent".into(),
                Value::Bool(data.bool_setting("tcpConcurrent", None)),
            );
        }
    }
    if let Some(Value::Object(dns)) = root.get_mut("dns") {
        if let Some(Value::Array(arr)) = dns.get("rules").cloned() {
            dns.insert("rules".into(), Value::Array(migrate_dns_rules(&arr)));
        }
    }

    if purpose == Purpose::Test {
        root.insert("inbounds".into(), Value::Array(Vec::new()));
        if let Some(Value::Object(exp)) = root.get_mut("experimental") {
            exp.shift_remove("clash_api");
            exp.shift_remove("cache_file");
        }
    } else {
        if data.setting("serviceMode") == "proxy" {
            if let Some(Value::Array(inbounds)) = root.get("inbounds") {
                if inbounds
                    .iter()
                    .any(|i| i.get("type").and_then(Value::as_str) == Some("tun"))
                {
                    return Err("自定义覆盖配置含TUN，不能使用本地代理模式".to_string());
                }
            }
        }
        if let Some(Value::Object(exp)) = root.get_mut("experimental") {
            if let Some(Value::Object(api)) = exp.get_mut("clash_api") {
                api.shift_remove("secret");
                if purpose == Purpose::Main {
                    api.insert(
                        "external_controller".into(),
                        Value::String(format!("127.0.0.1:{}", parse_port(data.setting("apiPort"))?)),
                    );
                    if !secret.trim().is_empty() {
                        api.insert("secret".into(), Value::String(secret.to_string()));
                    }
                }
            }
        }
    }

    let core_kind = normalize_core_kind(data.setting("proxyCore"));
    if purpose != Purpose::Export && core_kind != CORE_SING_BOX {
        root.insert(
            EXPERIMENTAL_CORE_KEY.into(),
            Value::String(core_kind.to_string()),
        );
    }

    let rendered = serde_json::to_string_pretty(&Value::Object(root)).map_err(|e| e.to_string())?;
    validate_config(&rendered)?;
    Ok(rendered)
}

pub fn validate_config(config: &str) -> Result<(), String> {
    let root: Value = serde_json::from_str(config).map_err(|e| format!("配置 JSON 无效: {e}"))?;
    let obj = root
        .as_object()
        .ok_or_else(|| "配置根节点必须是对象".to_string())?;
    let empty_arr = Vec::new();
    let outs = obj
        .get("outbounds")
        .and_then(Value::as_array)
        .unwrap_or(&empty_arr);
    let mut tags: HashSet<String> = HashSet::new();

    for o in outs {
        let m = o.as_object().ok_or_else(|| "outbound 无效".to_string())?;
        let otype = m
            .get("type")
            .and_then(Value::as_str)
            .ok_or_else(|| "outbound 缺少 type".to_string())?;
        if otype.trim().is_empty() {
            return Err("outbound type 不能为空".to_string());
        }
        let tag = m
            .get("tag")
            .and_then(Value::as_str)
            .ok_or_else(|| "outbound 缺少 tag".to_string())?;
        if !tags.insert(tag.to_string()) {
            return Err("重复 outbound tag".to_string());
        }
    }
    if let Some(eps) = obj.get("endpoints").and_then(Value::as_array) {
        for ep in eps {
            let tag = ep
                .get("tag")
                .and_then(Value::as_str)
                .ok_or_else(|| "endpoint 缺少 tag".to_string())?;
            if !tags.insert(tag.to_string()) {
                return Err("重复 outbound tag".to_string());
            }
        }
    }
    if let Some(final_tag) = obj
        .get("route")
        .and_then(|r| r.get("final"))
        .and_then(Value::as_str)
        .filter(|s| !s.trim().is_empty())
    {
        if !tags.contains(final_tag) {
            return Err("最终路由不存在".to_string());
        }
    }

    let mut graph: HashMap<String, Vec<String>> = HashMap::new();
    let mut collect_edges = |item: &Value| -> Result<(), String> {
        let m = item.as_object().ok_or_else(|| "outbound 无效".to_string())?;
        let tag = m
            .get("tag")
            .and_then(Value::as_str)
            .ok_or_else(|| "缺少 tag".to_string())?;
        let mut refs = Vec::new();
        if let Some(d) = m.get("detour") {
            let ds = d
                .as_str()
                .ok_or_else(|| "detour 无效".to_string())?;
            if !tags.contains(ds) {
                return Err("代理链引用不存在".to_string());
            }
            if !ds.trim().is_empty() {
                refs.push(ds.to_string());
            }
        }
        if let Some(Value::Array(arr)) = m.get("outbounds") {
            for r in arr {
                let rs = r
                    .as_str()
                    .ok_or_else(|| "组引用不存在".to_string())?;
                if !tags.contains(rs) {
                    return Err("组引用不存在".to_string());
                }
                refs.push(rs.to_string());
            }
        }
        graph.insert(tag.to_string(), refs);
        Ok(())
    };
    for o in outs {
        collect_edges(o)?;
    }
    if let Some(eps) = obj.get("endpoints").and_then(Value::as_array) {
        for ep in eps {
            collect_edges(ep)?;
        }
    }

    let mut done: HashSet<String> = HashSet::new();
    let mut active: HashSet<String> = HashSet::new();
    fn visit(
        tag: &str,
        graph: &HashMap<String, Vec<String>>,
        done: &mut HashSet<String>,
        active: &mut HashSet<String>,
    ) -> Result<(), String> {
        if done.contains(tag) {
            return Ok(());
        }
        if !active.insert(tag.to_string()) {
            return Err("代理链存在环".to_string());
        }
        if let Some(edges) = graph.get(tag) {
            for e in edges {
                visit(e, graph, done, active)?;
            }
        }
        active.remove(tag);
        done.insert(tag.to_string());
        Ok(())
    }
    for k in graph.keys() {
        visit(k, &graph, &mut done, &mut active)?;
    }

    fn check_rule(rule: &Value, tags: &HashSet<String>) -> Result<(), String> {
        let Some(m) = rule.as_object() else {
            return Ok(());
        };
        if let Some(o) = m.get("outbound") {
            let os = o.as_str().ok_or_else(|| "规则目标不存在".to_string())?;
            if !tags.contains(os) {
                return Err("规则目标不存在".to_string());
            }
        }
        if let Some(Value::Array(arr)) = m.get("domain_regex") {
            for r in arr {
                let pat = r
                    .as_str()
                    .ok_or_else(|| "域名正则无效".to_string())?;
                Regex::new(pat).map_err(|e| format!("域名正则无效: {e}"))?;
            }
        }
        if let Some(Value::Array(sub)) = m.get("rules") {
            for s in sub {
                check_rule(s, tags)?;
            }
        }
        Ok(())
    }
    if let Some(Value::Array(r_arr)) = obj.get("route").and_then(|r| r.get("rules")) {
        for r in r_arr {
            check_rule(r, &tags)?;
        }
    }
    Ok(())
}

// Re-export smart_target_node_ids so config_builder callers can access it cleanly.
pub fn config_smart_target_node_ids(data: &AppData, target: &str) -> Vec<i64> {
    smart_target_node_ids(data, target)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::models::{setting_default, Group, Node, RouteRule};

    fn sample_app_data(settings: &[(&str, &str)]) -> AppData {
        let mut data = AppData {
            nodes: vec![Node {
                id: 1,
                group_id: 1,
                name: "Test Node".to_string(),
                outbound: r#"{"type":"socks","server":"127.0.0.1","server_port":1080}"#.to_string(),
                share_link: String::new(),
                ping: -1,
                tx: 0,
                rx: 0,
                order: 0,
                status: 0,
                metadata: "{}".to_string(),
            }],
            groups: vec![Group {
                id: 1,
                name: "Default".to_string(),
                subscription_url: String::new(),
                enabled: true,
                order: 0,
                updated_at: 0,
                user_info: String::new(),
                front_proxy: 0,
                landing_proxy: 0,
                options: "{}".to_string(),
            }],
            rules: vec![RouteRule {
                id: 1,
                name: "Direct Example".to_string(),
                domains: "example.com".to_string(),
                packages: String::new(),
                ip_cidrs: String::new(),
                outbound: "direct".to_string(),
                enabled: true,
                order: 0,
                advanced: "{}".to_string(),
                prioritize: false,
            }],
            ..Default::default()
        };
        data.settings.insert("selectedNodeId".into(), "1".into());
        data.settings.insert("selectedGroupId".into(), "1".into());
        for (k, v) in settings {
            data.settings.insert((*k).into(), (*v).into());
        }
        data
    }

    #[test]
    fn block_webrtc_defaults_off_and_inserts_rules_in_rule_and_global_modes() {
        assert_eq!(setting_default("blockWebRtc"), "false");

        let default_cfg: Value =
            serde_json::from_str(&build_config(&sample_app_data(&[]), Purpose::Main, 0, "sec", None).unwrap())
                .unwrap();
        let default_rules = default_cfg["route"]["rules"].as_array().unwrap();
        assert!(!default_rules
            .iter()
            .any(|r| r.get("action").and_then(Value::as_str) == Some("reject")));

        for mode in ["rule", "global", "direct"] {
            let enabled_data = sample_app_data(&[("routeMode", mode), ("blockWebRtc", "true")]);
            let cfg: Value =
                serde_json::from_str(&build_config(&enabled_data, Purpose::Main, 0, "sec", None).unwrap())
                    .unwrap();
            let rules = cfg["route"]["rules"].as_array().unwrap();
            let loopback_idx = rules
                .iter()
                .position(|r| {
                    *r == json!({
                        "ip_cidr": ["127.0.0.0/8", "::1/128"],
                        "action": "route",
                        "outbound": "direct",
                    })
                })
                .expect("missing loopback direct exception rule");
            let stun_idx = rules
                .iter()
                .position(|r| *r == json!({"protocol": ["stun"], "action": "reject"}))
                .expect("missing stun reject rule");
            let udp_idx = rules
                .iter()
                .position(|r| *r == json!({"network": "udp", "port": [3478, 5349, 19302], "action": "reject"}))
                .expect("missing udp port reject rule");
            let regex_idx = rules
                .iter()
                .position(|r| *r == json!({"domain_regex": ["^(stun|turn)\\."], "action": "reject"}))
                .expect("missing domain_regex reject rule");
            assert!(loopback_idx < stun_idx && stun_idx < udp_idx && udp_idx < regex_idx);
            let sniff_idx = rules
                .iter()
                .position(|r| *r == json!({"network": "udp", "action": "sniff"}))
                .expect("missing udp sniff rule");
            let tcp_sniff_idx = rules
                .iter()
                .position(|r| {
                    r.get("type").and_then(Value::as_str) == Some("logical")
                        && r.get("action").and_then(Value::as_str) == Some("sniff")
                        && r.get("timeout").and_then(Value::as_str) == Some("100ms")
                })
                .expect("missing tcp logical sniff rule");
            assert!(sniff_idx < tcp_sniff_idx && tcp_sniff_idx < loopback_idx);
            // Global sniff is already enabled, so no extra targeted stun sniff rule is emitted.
            assert!(!rules.iter().any(|r| {
                *r == json!({"network": "udp", "action": "sniff", "sniffer": ["stun"]})
            }));
            if let Some(first_non_loopback_route_idx) = rules.iter().enumerate().position(|(i, r)| {
                i != loopback_idx && r.get("action").and_then(Value::as_str) == Some("route")
            }) {
                assert!(regex_idx < first_non_loopback_route_idx);
            }
        }

        let disabled_again = sample_app_data(&[("routeMode", "global"), ("blockWebRtc", "false")]);
        let restored: Value =
            serde_json::from_str(&build_config(&disabled_again, Purpose::Main, 0, "sec", None).unwrap())
                .unwrap();
        let restored_rules = restored["route"]["rules"].as_array().unwrap();
        assert!(!restored_rules
            .iter()
            .any(|r| r.get("action").and_then(Value::as_str) == Some("reject")));
    }

    #[test]
    fn block_webrtc_injects_targeted_udp_stun_sniff_when_global_sniff_is_off() {
        let data = sample_app_data(&[("sniff", "false"), ("blockWebRtc", "true"), ("routeMode", "rule")]);
        let cfg: Value =
            serde_json::from_str(&build_config(&data, Purpose::Main, 0, "sec", None).unwrap())
                .unwrap();
        let rules = cfg["route"]["rules"].as_array().unwrap();
        assert!(!rules.iter().any(|r| *r == json!({"action": "sniff"})));
        let loopback_idx = rules
            .iter()
            .position(|r| {
                *r == json!({
                    "ip_cidr": ["127.0.0.0/8", "::1/128"],
                    "action": "route",
                    "outbound": "direct",
                })
            })
            .expect("missing loopback direct rule");
        let stun_sniff_idx = rules
            .iter()
            .position(|r| *r == json!({"network": "udp", "action": "sniff", "sniffer": ["stun"]}))
            .expect("missing targeted UDP STUN sniff rule");
        let stun_reject_idx = rules
            .iter()
            .position(|r| *r == json!({"protocol": ["stun"], "action": "reject"}))
            .expect("missing stun reject rule");
        assert!(loopback_idx < stun_sniff_idx && stun_sniff_idx < stun_reject_idx);
    }

    #[test]
    fn block_webrtc_is_not_added_for_test_purpose() {
        let data = sample_app_data(&[("blockWebRtc", "true")]);
        let cfg: Value =
            serde_json::from_str(&build_config(&data, Purpose::Test, 1, "sec", None).unwrap())
                .unwrap();
        let rules = cfg["route"]["rules"].as_array().unwrap();
        assert!(rules.is_empty());
    }

    #[test]
    fn defaults_mtu_9000_tcp_sniff_excludes_server_first_ports_and_omits_deprecated_dns_cache_options() {
        assert_eq!(setting_default("mtu"), "9000");
        let data = sample_app_data(&[]);
        let cfg: Value =
            serde_json::from_str(&build_config(&data, Purpose::Main, 0, "sec", None).unwrap())
                .unwrap();

        let tun = cfg["inbounds"]
            .as_array()
            .unwrap()
            .iter()
            .find(|i| i.get("type").and_then(Value::as_str) == Some("tun"))
            .expect("missing tun inbound");
        assert_eq!(tun["mtu"], json!(9000));

        assert!(cfg["dns"].get("independent_cache").is_none());
        assert!(cfg["experimental"]["cache_file"].get("store_rdrc").is_none());

        let rules = cfg["route"]["rules"].as_array().unwrap();
        assert_eq!(rules[0], json!({ "network": "udp", "action": "sniff" }));
        assert_eq!(
            rules[1],
            json!({
                "type": "logical",
                "mode": "and",
                "rules": [
                    { "network": "tcp" },
                    {
                        "port": [22, 25, 110, 143, 465, 587, 993, 995, 3306, 5432, 6379],
                        "invert": true
                    }
                ],
                "action": "sniff",
                "timeout": "100ms"
            })
        );
        assert_eq!(rules[2], json!({ "protocol": "dns", "action": "hijack-dns" }));
    }

    #[test]
    fn system_stack_keeps_fakedns_dns_hijack_webrtc_reject_and_dual_stack_tun() {
        assert_eq!(setting_default("tunStack"), "mixed");
        let data = sample_app_data(&[
            ("tunStack", "system"),
            ("fakeDns", "true"),
            ("blockWebRtc", "true"),
            ("ipv6Mode", "prefer_ipv4"),
        ]);
        let cfg: Value =
            serde_json::from_str(&build_config(&data, Purpose::Main, 0, "sec", None).unwrap())
                .unwrap();

        let tun = cfg["inbounds"]
            .as_array()
            .unwrap()
            .iter()
            .find(|i| i.get("type").and_then(Value::as_str) == Some("tun"))
            .expect("missing tun inbound");
        assert_eq!(tun["stack"], json!("system"));
        assert_eq!(tun["mtu"], json!(9000));
        let tun_addrs = tun["address"].as_array().unwrap();
        assert_eq!(tun_addrs.len(), 2);

        let dns_servers = cfg["dns"]["servers"].as_array().unwrap();
        let fake = dns_servers
            .iter()
            .find(|s| s.get("tag").and_then(Value::as_str) == Some("dns-fake"))
            .expect("missing dns-fake server");
        assert_eq!(fake["type"], json!("fakeip"));
        assert!(fake.get("inet4_range").is_some());
        assert!(fake.get("inet6_range").is_some());

        let rules = cfg["route"]["rules"].as_array().unwrap();
        assert_eq!(rules[0], json!({ "network": "udp", "action": "sniff" }));
        assert_eq!(rules[1]["type"], json!("logical"));
        assert_eq!(rules[1]["action"], json!("sniff"));
        assert_eq!(rules[2], json!({ "protocol": "dns", "action": "hijack-dns" }));
        let loopback_idx = rules
            .iter()
            .position(|r| {
                r.get("action").and_then(Value::as_str) == Some("route")
                    && r.get("outbound").and_then(Value::as_str) == Some("direct")
                    && r.get("ip_cidr").and_then(Value::as_array).is_some()
            })
            .expect("missing loopback direct exception");
        let stun_idx = rules
            .iter()
            .position(|r| {
                r.get("action").and_then(Value::as_str) == Some("reject")
                    && r.get("protocol") == Some(&json!(["stun"]))
            })
            .expect("missing stun reject");
        let udp_port_idx = rules
            .iter()
            .position(|r| {
                r.get("action").and_then(Value::as_str) == Some("reject")
                    && r.get("network").and_then(Value::as_str) == Some("udp")
                    && r.get("port") == Some(&json!([3478, 5349, 19302]))
            })
            .expect("missing webrtc udp port reject");
        assert!(loopback_idx < stun_idx && stun_idx < udp_port_idx);
    }

    #[test]
    fn direct_package_name_rule_generates_direct_dns_rule_and_bypasses_fakeip() {
        let mut data = sample_app_data(&[("fakeDns", "true"), ("enableDnsRouting", "true")]);
        data.settings
            .insert("smartCustom.orca.name".into(), "Orca".into());
        data.settings
            .insert("smartCustom.orca.packages".into(), "com.example.orca".into());
        data.settings
            .insert("smart.orca.target".into(), "direct".into());
        let installed: HashSet<String> = ["com.example.orca".to_string()].into_iter().collect();

        let cfg: Value = serde_json::from_str(
            &build_config(&data, Purpose::Main, 0, "sec", Some(&installed)).unwrap(),
        )
        .unwrap();

        let route_rules = cfg["route"]["rules"].as_array().unwrap();
        assert!(route_rules.iter().any(|r| {
            r.get("package_name") == Some(&json!(["com.example.orca"]))
                && r.get("outbound").and_then(Value::as_str) == Some("direct")
        }));

        let dns_rules = cfg["dns"]["rules"].as_array().unwrap();
        let direct_idx = dns_rules
            .iter()
            .position(|r| {
                r.get("package_name") == Some(&json!(["com.example.orca"]))
                    && r.get("server").and_then(Value::as_str) == Some("dns-direct")
            })
            .expect("missing direct package_name DNS rule");
        let fake_idx = dns_rules
            .iter()
            .position(|r| r.get("server").and_then(Value::as_str) == Some("dns-fake"))
            .expect("missing dns-fake rule");
        assert!(
            direct_idx < fake_idx,
            "direct package_name DNS rule must precede dns-fake"
        );
        assert!(
            !dns_rules.iter().any(|r| {
                r.get("package_name") == Some(&json!(["com.example.orca"]))
                    && r.get("server").and_then(Value::as_str) == Some("dns-fake")
            }),
            "direct package_name must not be intercepted by dns-fake"
        );
    }

    #[test]
    fn test_batch_context_matches_single_build_for_normal_detour_derived_and_chain_nodes() {
        let mut data = sample_app_data(&[]);
        data.groups = vec![
            Group {
                id: 1,
                name: "main".to_string(),
                subscription_url: String::new(),
                updated_at: 0,
                order: 0,
                enabled: true,
                front_proxy: -1,
                landing_proxy: -1,
                user_info: String::new(),
                options: "{}".to_string(),
            },
            Group {
                id: 2,
                name: "derived-broken".to_string(),
                subscription_url: String::new(),
                updated_at: 0,
                order: 1,
                enabled: true,
                front_proxy: -1,
                landing_proxy: -1,
                user_info: String::new(),
                options: r#"{"chainSourceGroupId":999}"#.to_string(),
            },
        ];
        data.nodes = vec![
            Node {
                id: 1,
                group_id: 1,
                name: "plain".to_string(),
                outbound: r#"{"type":"socks","server":"10.0.2.2","server_port":19081}"#.to_string(),
                share_link: String::new(),
                ping: -1,
                tx: 0,
                rx: 0,
                order: 0,
                status: 0,
                metadata: r#"{"sourceTag":"upstream-ok"}"#.to_string(),
            },
            Node {
                id: 2,
                group_id: 1,
                name: "detour-broken".to_string(),
                outbound: r#"{"type":"socks","server":"10.0.2.2","server_port":19082,"detour":"missing-upstream"}"#.to_string(),
                share_link: String::new(),
                ping: -1,
                tx: 0,
                rx: 0,
                order: 1,
                status: 0,
                metadata: "{}".to_string(),
            },
            Node {
                id: 3,
                group_id: 1,
                name: "detour-ok".to_string(),
                outbound: r#"{"type":"socks","server":"10.0.2.2","server_port":19083,"detour":"upstream-ok"}"#.to_string(),
                share_link: String::new(),
                ping: -1,
                tx: 0,
                rx: 0,
                order: 2,
                status: 0,
                metadata: "{}".to_string(),
            },
            Node {
                id: 4,
                group_id: 2,
                name: "derived-member".to_string(),
                outbound: r#"{"type":"socks","server":"10.0.2.2","server_port":19084}"#.to_string(),
                share_link: String::new(),
                ping: -1,
                tx: 0,
                rx: 0,
                order: 0,
                status: 0,
                metadata: "{}".to_string(),
            },
            Node {
                id: 5,
                group_id: 1,
                name: "multi-hop".to_string(),
                outbound: r#"{"type":"chain","node_ids":[1,6]}"#.to_string(),
                share_link: String::new(),
                ping: -1,
                tx: 0,
                rx: 0,
                order: 3,
                status: 0,
                metadata: "{}".to_string(),
            },
            Node {
                id: 6,
                group_id: 1,
                name: "unicode-escaped".to_string(),
                outbound: r#"{"type":"socks","server":"10.0.2.2","server_port":19086}"#.to_string(),
                share_link: String::new(),
                ping: -1,
                tx: 0,
                rx: 0,
                order: 4,
                status: 0,
                metadata: r#"{"\u0073ourceTag":"esc-up","\u0063ustomConfig":{"log":{"level":"debug"}}}"#.to_string(),
            },
            Node {
                id: 7,
                group_id: 1,
                name: "detour-to-escaped".to_string(),
                outbound: r#"{"type":"socks","server":"10.0.2.2","server_port":19087,"detour":"esc-up"}"#.to_string(),
                share_link: String::new(),
                ping: -1,
                tx: 0,
                rx: 0,
                order: 5,
                status: 0,
                metadata: "{}".to_string(),
            },
        ];

        let batch = TestBatchContext::new(data.clone()).unwrap();
        // Successful builds: verify unwrap + exact byte parity + real config semantics.
        for id in [1i64, 2, 3, 4, 5, 6, 7] {
            let single = build_config(&data, Purpose::Test, id, "", None).unwrap();
            let batched = batch.build_for_node(id).unwrap();
            assert_eq!(single, batched, "mismatch for node {id}");
        }
        // Plain node (1) and valid detour node (3) must emit socks outbounds with expected detour target.
        let cfg1: Value = serde_json::from_str(&batch.build_for_node(1).unwrap()).unwrap();
        assert!(cfg1["outbounds"].as_array().unwrap().iter().any(|o| o["tag"] == "node-1" && o["type"] == "socks" && o.get("detour").is_none()));
        let cfg3: Value = serde_json::from_str(&batch.build_for_node(3).unwrap()).unwrap();
        let out3 = cfg3["outbounds"].as_array().unwrap();
        let node3_detour = out3.iter().find(|o| o["tag"] == "node-3").and_then(|o| o.get("detour")).and_then(Value::as_str).expect("node-3 detour");
        assert!(out3.iter().any(|o| o["tag"] == node3_detour && o["server_port"] == json!(19081)));
        // Broken detour (2) & broken derived group (4) must degrade to block outbounds.
        let cfg2: Value = serde_json::from_str(&batch.build_for_node(2).unwrap()).unwrap();
        assert!(cfg2["outbounds"].as_array().unwrap().iter().any(|o| o["tag"] == "node-2" && o["type"] == "block"));
        let cfg4: Value = serde_json::from_str(&batch.build_for_node(4).unwrap()).unwrap();
        assert!(cfg4["outbounds"].as_array().unwrap().iter().any(|o| o["tag"] == "node-4" && o["type"] == "block"));
        // Multi-hop chain (5: [1,6]) emits hop 1 (port 19081) as node-5 detouring via hop 6 (port 19086).
        let cfg5: Value = serde_json::from_str(&batch.build_for_node(5).unwrap()).unwrap();
        let out5 = cfg5["outbounds"].as_array().unwrap();
        let node5_detour = out5.iter().find(|o| o["tag"] == "node-5" && o["server_port"] == json!(19081)).and_then(|o| o.get("detour")).and_then(Value::as_str).expect("node-5 detour");
        assert!(out5.iter().any(|o| o["tag"] == node5_detour && o["server_port"] == json!(19086)));
        // Unicode-escaped customConfig (6: non-default "debug") and sourceTag detour target (7 -> port 19086).
        let cfg6: Value = serde_json::from_str(&batch.build_for_node(6).unwrap()).unwrap();
        assert_eq!(cfg6["log"]["level"], json!("debug"));
        let cfg7: Value = serde_json::from_str(&batch.build_for_node(7).unwrap()).unwrap();
        let out7 = cfg7["outbounds"].as_array().unwrap();
        let node7_detour = out7.iter().find(|o| o["tag"] == "node-7" && o["server_port"] == json!(19087)).and_then(|o| o.get("detour")).and_then(Value::as_str).expect("node-7 detour");
        assert!(out7.iter().any(|o| o["tag"] == node7_detour && o["server_port"] == json!(19086)));
    }

    #[test]
    fn prunes_unused_wireguard_endpoints_in_main_but_keeps_selected_and_routed() {
        let priv_key = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=";
        let pub_key = "AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI=";
        let mut data = sample_app_data(&[("selectedNodeId", "1"), ("selectedGroupId", "1")]);
        data.nodes.push(Node {
            id: 2,
            group_id: 1,
            name: "WARP-Idle".to_string(),
            outbound: format!(
                r#"{{"type":"wireguard","address":["172.16.0.2/32"],"private_key":"{priv_key}","peers":[{{"address":"198.51.100.10","port":500,"public_key":"{pub_key}","allowed_ips":["0.0.0.0/0"]}}]}}"#
            ),
            share_link: String::new(),
            ping: -1,
            tx: 0,
            rx: 0,
            order: 1,
            status: 0,
            metadata: r#"{"sourceTag":"WARP-IDLE"}"#.to_string(),
        });
        data.nodes.push(Node {
            id: 3,
            group_id: 1,
            name: "Chained-Idle".to_string(),
            outbound: r#"{"type":"socks","server":"203.0.113.10","server_port":10801,"detour":"WARP-IDLE"}"#.to_string(),
            share_link: String::new(),
            ping: -1,
            tx: 0,
            rx: 0,
            order: 2,
            status: 0,
            metadata: "{}".to_string(),
        });
        data.nodes.push(Node {
            id: 4,
            group_id: 1,
            name: "WARP-Routed".to_string(),
            outbound: format!(
                r#"{{"type":"wireguard","address":["172.16.0.3/32"],"private_key":"{priv_key}","peers":[{{"address":"198.51.100.11","port":500,"public_key":"{pub_key}","allowed_ips":["0.0.0.0/0"]}}]}}"#
            ),
            share_link: String::new(),
            ping: -1,
            tx: 0,
            rx: 0,
            order: 3,
            status: 0,
            metadata: "{}".to_string(),
        });

        // 1. None of the WG nodes are selected or routed -> all WG endpoints & dependent wrappers pruned in Main.
        let main_none: Value =
            serde_json::from_str(&build_config(&data, Purpose::Main, 0, "secret", None).unwrap())
                .unwrap();
        assert!(main_none.get("endpoints").is_none());
        let outs_none = main_none["outbounds"].as_array().unwrap();
        assert!(!outs_none.iter().any(|o| o["tag"] == "node-3"));
        let proxy_outs = outs_none
            .iter()
            .find(|o| o["tag"] == "proxy")
            .unwrap()["outbounds"]
            .as_array()
            .unwrap();
        assert_eq!(proxy_outs, &vec![json!("node-1")]);

        // Export still retains all endpoints.
        let exported: Value =
            serde_json::from_str(&build_config(&data, Purpose::Export, 0, "", None).unwrap())
                .unwrap();
        assert!(exported["endpoints"].as_array().unwrap().len() >= 2);

        // 2. Selecting chained WARP node-3 keeps its WireGuard detour endpoint while still pruning WARP-Routed (node-4).
        let mut sel_chain = data.clone();
        sel_chain.settings.insert("selectedNodeId".into(), "3".into());
        let main_chain: Value = serde_json::from_str(
            &build_config(&sel_chain, Purpose::Main, 0, "secret", None).unwrap(),
        )
        .unwrap();
        let eps_chain = main_chain["endpoints"].as_array().unwrap();
        assert_eq!(eps_chain.len(), 1);
        assert_ne!(eps_chain[0]["tag"], json!("node-4"));

        // 3. Smart-routing to node-4 keeps only node-4's WG endpoint while pruning WARP-Idle & Chained-Idle.
        let mut smart_wg = data.clone();
        smart_wg.settings.insert("smart.ai.target".into(), "node:4".into());
        smart_wg
            .settings
            .insert("smartRules.ai".into(), "DOMAIN,chatgpt.com".into());
        let main_smart: Value = serde_json::from_str(
            &build_config(&smart_wg, Purpose::Main, 0, "secret", None).unwrap(),
        )
        .unwrap();
        let eps_smart = main_smart["endpoints"].as_array().unwrap();
        assert_eq!(eps_smart.len(), 1);
        assert_eq!(eps_smart[0]["tag"], json!("node-4"));

        // 4. Custom remote rule_set download_detour pointing to unselected chained WARP (node-3) must NOT be pruned.
        let mut custom_rs = data.clone();
        custom_rs.settings.insert(
            "globalCustomConfig".into(),
            r#"{"route":{"+rule_set":[{"type":"remote","tag":"custom-rs","format":"binary","url":"https://example.test/rs.srs","download_detour":"node-3"}]}}"#.into(),
        );
        let main_rs: Value = serde_json::from_str(
            &build_config(&custom_rs, Purpose::Main, 0, "secret", None).unwrap(),
        )
        .unwrap();
        let eps_rs = main_rs["endpoints"].as_array().unwrap();
        assert_eq!(eps_rs.len(), 1);
        assert!(main_rs["outbounds"]
            .as_array()
            .unwrap()
            .iter()
            .any(|o| o["tag"] == "node-3"));

        // 5. ntp.detour, clash_api.external_ui_download_detour, and services[].detour must each retain WireGuard endpoints.
        for (label, custom_json) in [
            (
                "ntp.detour",
                r#"{"ntp":{"enabled":true,"server":"time.apple.com","detour":"node-4"}}"#,
            ),
            (
                "clash_api.external_ui_download_detour",
                r#"{"experimental":{"clash_api":{"external_ui_download_detour":"node-4"}}}"#,
            ),
            (
                "services.detour",
                r#"{"services":[{"type":"resolved","tag":"svc-1","detour":"node-4"}]}"#,
            ),
        ] {
            let mut custom_case = data.clone();
            custom_case
                .settings
                .insert("globalCustomConfig".into(), custom_json.into());
            let built: Value = serde_json::from_str(
                &build_config(&custom_case, Purpose::Main, 0, "secret", None).unwrap(),
            )
            .unwrap();
            let eps = built["endpoints"]
                .as_array()
                .unwrap_or_else(|| panic!("{label} dropped endpoints"));
            assert_eq!(eps.len(), 1, "{label} should retain exactly node-4");
            assert_eq!(eps[0]["tag"], json!("node-4"), "{label} tag mismatch");
            assert_eq!(eps[0]["workers"], json!(2), "{label} should default workers to 2");
        }

        // 6. Explicit positive WireGuard workers must be respected; non-proxy selector (merge-*) must prune unselected WG.
        let mut explicit_workers = data.clone();
        explicit_workers.nodes[1].outbound = format!(
            r#"{{"type":"wireguard","workers":4,"address":["172.16.0.2/32"],"private_key":"{priv_key}","peers":[{{"address":"198.51.100.10","port":500,"public_key":"{pub_key}","allowed_ips":["0.0.0.0/0"]}}]}}"#
        );
        explicit_workers.settings.insert("selectedNodeId".into(), "2".into());
        let built_workers: Value = serde_json::from_str(
            &build_config(&explicit_workers, Purpose::Main, 0, "secret", None).unwrap(),
        )
        .unwrap();
        assert_eq!(built_workers["endpoints"][0]["workers"], json!(4));

        // 7. Non-proxy selector (merge group) selecting non-WG node-1 must prune unselected WG node-4.
        let mut merge_case = data.clone();
        merge_case.merges.push(crate::models::MergeGroup {
            id: 9,
            name: "MergeSelect".to_string(),
            node_ids: vec![1, 4],
            group_ids: vec![],
            mode: "selector".to_string(),
            selected_id: 1,
        });
        merge_case
            .settings
            .insert("smart.ai.target".into(), "merge:9".into());
        merge_case
            .settings
            .insert("smartRules.ai".into(), "DOMAIN,chatgpt.com".into());
        let built_merge_non_wg: Value = serde_json::from_str(
            &build_config(&merge_case, Purpose::Main, 0, "secret", None).unwrap(),
        )
        .unwrap();
        assert!(
            built_merge_non_wg.get("endpoints").is_none(),
            "unselected WG inside merge selector should be pruned"
        );

        // Selecting WG node-4 inside merge selector retains only node-4.
        merge_case.merges[0].selected_id = 4;
        let built_merge_wg: Value = serde_json::from_str(
            &build_config(&merge_case, Purpose::Main, 0, "secret", None).unwrap(),
        )
        .unwrap();
        let merge_eps = built_merge_wg["endpoints"].as_array().unwrap();
        assert_eq!(merge_eps.len(), 1);
        assert_eq!(merge_eps[0]["tag"], json!("node-4"));
        assert_eq!(merge_eps[0]["workers"], json!(2));

        // 8. route.find_process must be false when statsEnabled=false and no process rules exist.
        let mut no_stats = data.clone();
        no_stats.settings.insert("statsEnabled".into(), "false".into());
        let built_no_stats: Value = serde_json::from_str(
            &build_config(&no_stats, Purpose::Main, 0, "secret", None).unwrap(),
        )
        .unwrap();
        assert_eq!(built_no_stats["route"]["find_process"], json!(false));
    }

    #[test]
    fn prunes_unused_anytls_and_orphan_merges_and_dedups_smart_auto_and_passes_urltest_options() {
        let mut data = sample_app_data(&[("selectedNodeId", "1"), ("selectedGroupId", "1")]);
        data.groups[0].subscription_url = "https://sub.example/list".to_string();
        data.nodes.push(Node {
            id: 10,
            group_id: 1,
            name: "AnyTLS-Idle".to_string(),
            outbound: r#"{"type":"anytls","server":"anytls.example","server_port":443,"password":"pw","tls":{"enabled":true}}"#.to_string(),
            share_link: String::new(),
            ping: -1,
            tx: 0,
            rx: 0,
            order: 1,
            status: 0,
            metadata: "{}".to_string(),
        });
        data.merges.push(crate::models::MergeGroup {
            id: 50,
            name: "OrphanMerge".to_string(),
            node_ids: vec![1, 10],
            group_ids: vec![],
            mode: "urltest".to_string(),
            selected_id: 0,
        });
        data.merges.push(crate::models::MergeGroup {
            id: 51,
            name: "ActiveMerge".to_string(),
            node_ids: vec![1],
            group_ids: vec![],
            mode: "urltest".to_string(),
            selected_id: 0,
        });
        // Two smart services sharing identical `auto` members + one referencing merge:51 + duplicate rule lines.
        data.settings.insert("smart.google.target".into(), "auto".into());
        data.settings.insert(
            "smartRules.google".into(),
            "DOMAIN-SUFFIX,google.com\nDOMAIN-SUFFIX,google.com\nDOMAIN,www.google.com\nDOMAIN,www.google.com".into(),
        );
        data.settings.insert("smart.ai.target".into(), "auto".into());
        data.settings.insert("smartRules.ai".into(), "DOMAIN-SUFFIX,openai.com".into());
        data.settings.insert("smart.netflix.target".into(), "merge:51".into());
        data.settings.insert("smartRules.netflix".into(), "DOMAIN-SUFFIX,netflix.com".into());

        // Verify mild new defaults: urlTestTolerance=50, tcpConcurrent=false, tunStack=mixed, statsEnabled=true.
        assert_eq!(data.setting("urlTestTolerance"), "50");
        assert!(!data.bool_setting("tcpConcurrent", None));
        assert_eq!(data.setting("tunStack"), "mixed");
        assert!(data.bool_setting("statsEnabled", None));

        // 1. In Main: orphan merge-50 is dropped; active merge-51 kept; identical smart-ai & smart-google share one urltest group;
        //    unselected anytls (node-10) is dropped if not in active auto group, OR kept when auto group includes it.
        //    First verify with smart.*.target = off so node-10 is strictly unselected:
        let mut idle_anytls_data = data.clone();
        idle_anytls_data.settings.insert("smart.google.target".into(), "off".into());
        idle_anytls_data.settings.insert("smart.ai.target".into(), "off".into());
        let main_idle: Value = serde_json::from_str(
            &build_config(&idle_anytls_data, Purpose::Main, 0, "secret", None).unwrap(),
        )
        .unwrap();
        let idle_outs = main_idle["outbounds"].as_array().unwrap();
        assert!(!idle_outs.iter().any(|o| o["tag"] == "node-10"), "unselected anytls must be pruned in Main");
        assert!(!idle_outs.iter().any(|o| o["tag"] == "merge-50"), "orphan merge-50 must be pruned in Main");
        let merge51 = idle_outs.iter().find(|o| o["tag"] == "merge-51").expect("routed merge-51 must remain");
        assert_eq!(merge51["tolerance"], json!(50));
        assert_eq!(merge51["timeout"], json!("4000ms"));
        assert_eq!(merge51["concurrency"], json!(6));

        // Selecting node-10 keeps anytls in Main.
        let mut selected_anytls = idle_anytls_data.clone();
        selected_anytls.settings.insert("selectedNodeId".into(), "10".into());
        let main_sel: Value = serde_json::from_str(
            &build_config(&selected_anytls, Purpose::Main, 0, "secret", None).unwrap(),
        )
        .unwrap();
        assert!(main_sel["outbounds"].as_array().unwrap().iter().any(|o| o["tag"] == "node-10"));

        // Export retains both anytls and orphan merge-50.
        let exported: Value = serde_json::from_str(
            &build_config(&idle_anytls_data, Purpose::Export, 0, "", None).unwrap(),
        )
        .unwrap();
        let exp_outs = exported["outbounds"].as_array().unwrap();
        assert!(exp_outs.iter().any(|o| o["tag"] == "node-10"));
        assert!(exp_outs.iter().any(|o| o["tag"] == "merge-50"));

        // 2. Deduplicated `smart-*` auto urltest groups & deduplicated smartRules lines.
        let main_dedup: Value = serde_json::from_str(
            &build_config(&data, Purpose::Main, 0, "secret", None).unwrap(),
        )
        .unwrap();
        let dedup_outs = main_dedup["outbounds"].as_array().unwrap();
        let smart_auto_groups: Vec<&Value> = dedup_outs
            .iter()
            .filter(|o| {
                o["type"] == "urltest"
                    && o["tag"]
                        .as_str()
                        .is_some_and(|t| t.starts_with("smart-"))
            })
            .collect();
        assert_eq!(
            smart_auto_groups.len(),
            1,
            "identical smart-* auto urltest groups must be merged into one"
        );
        let shared_tag = smart_auto_groups[0]["tag"].as_str().unwrap();
        assert_eq!(
            crate::runtime_logic::resolve_target_group(&data, "auto", "google")
                .unwrap()
                .tag,
            shared_tag
        );
        assert_eq!(
            crate::runtime_logic::resolve_target_group(&data, "auto", "ai")
                .unwrap()
                .tag,
            shared_tag
        );
        let route_rules = main_dedup["route"]["rules"].as_array().unwrap();
        let google_rule = route_rules
            .iter()
            .find(|r| r.get("domain_suffix") == Some(&json!(["google.com"])))
            .expect("google rule with deduplicated domain_suffix");
        assert_eq!(google_rule["domain"], json!(["www.google.com"]));
        assert_eq!(google_rule["outbound"], json!(shared_tag));
    }

    #[test]
    fn preserves_active_dynamic_chain_anytls_and_wireguard_candidates_but_prunes_inactive_ones() {
        let anytls_a = r#"{"type":"anytls","server":"front-a.example","server_port":443,"password":"p1","tls":{"enabled":true,"server_name":"front-a.example"}}"#;
        let anytls_b = r#"{"type":"anytls","server":"front-b.example","server_port":443,"password":"p2","tls":{"enabled":true,"server_name":"front-b.example"}}"#;
        let wg_ep = r#"{"type":"wireguard","address":["10.7.0.2/32"],"private_key":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=","peers":[{"address":"203.0.113.10","port":51820,"public_key":"BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=","allowed_ips":["0.0.0.0/0"]}]}"#;
        let socks_hop = r#"{"type":"socks","server":"mid.example","server_port":1080}"#;
        let anytls_land_a = r#"{"type":"anytls","server":"land-a.example","server_port":443,"password":"p3","tls":{"enabled":true,"server_name":"land-a.example"}}"#;
        let anytls_land_b = r#"{"type":"anytls","server":"land-b.example","server_port":443,"password":"p4","tls":{"enabled":true,"server_name":"land-b.example"}}"#;

        let mk_group = |id: i64, name: &str, order: i32| Group {
            id,
            name: name.into(),
            subscription_url: String::new(),
            order,
            enabled: true,
            front_proxy: 0,
            landing_proxy: 0,
            options: r#"{"groupIsSelector":true}"#.into(),
            updated_at: 0,
            user_info: String::new(),
        };
        let mk_node = |id: i64, group_id: i64, name: &str, outbound: &str, order: i32, metadata: &str| Node {
            id,
            group_id,
            name: name.into(),
            outbound: outbound.into(),
            share_link: String::new(),
            ping: -1,
            tx: 0,
            rx: 0,
            order,
            status: 0,
            metadata: metadata.into(),
        };

        let mut data = AppData {
            groups: vec![
                mk_group(1, "main", 0),
                mk_group(2, "front-pool", 1),
                mk_group(3, "landing-pool", 2),
            ],
            nodes: vec![
                // Active dynamic-front + dynamic-landing chain node
                mk_node(
                    100,
                    1,
                    "active-chain",
                    socks_hop,
                    0,
                    r#"{"chain":{"front":"group:2","landing":"group:3"}}"#,
                ),
                // Inactive dynamic-front chain node (unselected)
                mk_node(
                    101,
                    1,
                    "idle-chain",
                    socks_hop,
                    1,
                    r#"{"chain":{"front":"group:2","landing":"none"}}"#,
                ),
                // Front pool: all AnyTLS + WireGuard
                mk_node(201, 2, "front-anytls-a", anytls_a, 0, "{}"),
                mk_node(202, 2, "front-anytls-b", anytls_b, 1, "{}"),
                mk_node(203, 2, "front-wg", wg_ep, 2, "{}"),
                // Landing pool: all AnyTLS
                mk_node(301, 3, "land-anytls-a", anytls_land_a, 0, "{}"),
                mk_node(302, 3, "land-anytls-b", anytls_land_b, 1, "{}"),
            ],
            ..AppData::default()
        };
        data.settings
            .insert("selectedNodeId".into(), "100".into());

        let built: Value = serde_json::from_str(
            &build_config(&data, Purpose::Main, 0, "secret", None).unwrap(),
        )
        .unwrap();
        let outs = built["outbounds"].as_array().unwrap();
        let eps = built["endpoints"].as_array().unwrap();

        let front_sel = outs
            .iter()
            .find(|o| o["tag"] == "chain-100-front")
            .expect("active front dynamic selector must remain");
        let front_members: Vec<&str> = front_sel["outbounds"]
            .as_array()
            .unwrap()
            .iter()
            .filter_map(Value::as_str)
            .collect();
        assert!(
            front_members.contains(&"chain-100-front-201"),
            "front AnyTLS A must remain: {front_members:?}"
        );
        assert!(
            front_members.contains(&"chain-100-front-202"),
            "front AnyTLS B must remain: {front_members:?}"
        );
        assert!(
            front_members.contains(&"chain-100-front-203"),
            "front WG must remain: {front_members:?}"
        );
        assert!(outs.iter().any(|o| o["tag"] == "chain-100-front-201"));
        assert!(outs.iter().any(|o| o["tag"] == "chain-100-front-202"));
        assert!(eps.iter().any(|e| e["tag"] == "chain-100-front-203"));

        let landing_sel = outs
            .iter()
            .find(|o| o["tag"] == "node-100")
            .expect("active landing dynamic selector must remain");
        let landing_members: Vec<&str> = landing_sel["outbounds"]
            .as_array()
            .unwrap()
            .iter()
            .filter_map(Value::as_str)
            .collect();
        assert!(
            landing_members.contains(&"chain-100-landing-301"),
            "landing AnyTLS A must remain"
        );
        assert!(
            landing_members.contains(&"chain-100-landing-302"),
            "landing AnyTLS B must remain"
        );
        assert!(outs.iter().any(|o| o["tag"] == "chain-100-landing-301"));
        assert!(outs.iter().any(|o| o["tag"] == "chain-100-landing-302"));
        assert!(outs.iter().any(|o| o["tag"] == "node-100-hop"));

        // Inactive chain-101's front AnyTLS/WG candidates must be pruned even while chain-100 is active.
        assert!(!outs.iter().any(|o| o["tag"] == "chain-101-front-201"));
        assert!(!eps.iter().any(|e| e["tag"] == "chain-101-front-203"));

        // Now select a plain node instead so chain-100 is inactive: its AnyTLS/WG candidates must be pruned.
        data.nodes.push(mk_node(400, 1, "plain-socks", socks_hop, 3, "{}"));
        data.settings
            .insert("selectedNodeId".into(), "400".into());
        let idle_built: Value = serde_json::from_str(
            &build_config(&data, Purpose::Main, 0, "secret", None).unwrap(),
        )
        .unwrap();
        let idle_outs = idle_built["outbounds"].as_array().unwrap();
        assert!(!idle_outs.iter().any(|o| o["tag"] == "chain-100-front-201"));
        assert!(!idle_outs.iter().any(|o| o["tag"] == "chain-100-landing-301"));
        assert!(idle_built.get("endpoints").is_none());
    }
}
