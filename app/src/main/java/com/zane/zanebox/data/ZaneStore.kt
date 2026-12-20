package com.zane.zanebox.data

import com.zane.zanebox.config.syncDerivedChains
import com.zane.zanebox.subscription.repairLegacySocksCredentials
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class NodeStatusUpdate(val id:Long, val outbound:String, val ping:Int, val status:Int)
data class StoreSnapshot(val data:AppData = AppData(), val structuralRevision:Long = 0L)

/**
 * SQLite serializes read-modify-write transactions across UI and :bg processes.
 *
 * Schema v4 keeps the AppData API but normalizes nodes out of the monolithic JSON blob:
 * - state.payload: lightweight AppData metadata only (groups, rules, merges; nodes=[] and settings={});
 * - nodes: normalized per-node rows preserving insertion order via `seq` (zero JSONObject parsing on load);
 * - node_status: ping/status/tx/rx rows with per-row `revision` for O(delta) incremental reads;
 * - kv: all settings (including traffic counters, rule lists, legacy migration blobs) with incremental `revision`.
 */
class ZaneStore(context:Context,databaseName:String="zanebox.db",autoLoad:Boolean=true) : SQLiteOpenHelper(context.applicationContext,databaseName,null,4) {
    private data class NodeState(val ping:Int=-1,val status:Int=0,val tx:Long=0,val rx:Long=0)
    private class Cache(
        val revision:Long,
        val statusRevision:Long,
        val statusDeleteRevision:Long,
        val kvRevision:Long,
        val base:AppData,
        val status:Map<Long,NodeState>,
        val kv:Map<String,String>,
        provided:AppData?=null,
        cachedNodesById:Map<Long,Node>?=null,
        cachedNodeIndexById:Map<Long,Int>?=null,
    ) {
        val merged:AppData by lazy { provided ?: merge(base,status,kv) }
        val nodesById:Map<Long,Node> by lazy {
            cachedNodesById ?: HashMap<Long,Node>(base.nodes.size * 4 / 3 + 1).apply { base.nodes.forEach { put(it.id,it) } }
        }
        val nodeIndexById:Map<Long,Int> by lazy {
            cachedNodeIndexById ?: HashMap<Long,Int>(base.nodes.size * 4 / 3 + 1).apply { base.nodes.forEachIndexed { idx,n -> put(n.id,idx) } }
        }
    }
    private val state = MutableStateFlow(AppData())
    val data:StateFlow<AppData> = state
    private val snapshotFlow = MutableStateFlow(StoreSnapshot())
    /** Atomic pair of AppData + structural revision (changes only on structural edits, never on ping/status updates). */
    val snapshotState:StateFlow<StoreSnapshot> = snapshotFlow
    @Volatile private var cache:Cache?=null
    init { setWriteAheadLoggingEnabled(true);if(autoLoad)reload() }
    override fun onConfigure(db:SQLiteDatabase) {
        super.onConfigure(db)
        db.execPerConnectionSQL("PRAGMA busy_timeout = 5000",null)
    }
    override fun onCreate(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS state(id INTEGER PRIMARY KEY CHECK(id=1),payload TEXT NOT NULL,revision INTEGER NOT NULL,status_revision INTEGER NOT NULL DEFAULT 0,kv_revision INTEGER NOT NULL DEFAULT 0,status_delete_revision INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE IF NOT EXISTS sequence(id INTEGER PRIMARY KEY CHECK(id=1),value INTEGER NOT NULL)")
        createPartTables(db)
        db.execSQL("INSERT OR IGNORE INTO state(id,payload,revision) VALUES(1,?,0)",arrayOf(AppData().toJson()))
        db.execSQL("INSERT OR IGNORE INTO sequence VALUES(1,0)")
    }
    private fun createPartTables(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS nodes(id INTEGER PRIMARY KEY,group_id INTEGER NOT NULL,name TEXT NOT NULL,outbound TEXT NOT NULL,share_link TEXT NOT NULL,ord INTEGER NOT NULL,metadata TEXT NOT NULL,seq INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS node_status(node_id INTEGER PRIMARY KEY,ping INTEGER NOT NULL,status INTEGER NOT NULL,tx INTEGER NOT NULL,rx INTEGER NOT NULL,revision INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_node_status_rev ON node_status(revision)")
        // value NULL is a tombstone so other processes can apply kv changes incrementally by revision.
        db.execSQL("CREATE TABLE IF NOT EXISTS kv(key TEXT PRIMARY KEY,value TEXT,revision INTEGER NOT NULL)")
    }
    override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int) {
        require(oldVersion in 1..3 && newVersion==4) { "数据库迁移未定义：$oldVersion → $newVersion" }
        if(oldVersion==1) {
            db.execSQL("ALTER TABLE state ADD COLUMN status_revision INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE state ADD COLUMN kv_revision INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE state ADD COLUMN status_delete_revision INTEGER NOT NULL DEFAULT 0")
            createPartTables(db)
        } else {
            db.execSQL("ALTER TABLE state ADD COLUMN status_delete_revision INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE node_status ADD COLUMN revision INTEGER NOT NULL DEFAULT 0")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_node_status_rev ON node_status(revision)")
            db.execSQL("CREATE TABLE IF NOT EXISTS nodes(id INTEGER PRIMARY KEY,group_id INTEGER NOT NULL,name TEXT NOT NULL,outbound TEXT NOT NULL,share_link TEXT NOT NULL,ord INTEGER NOT NULL,metadata TEXT NOT NULL,seq INTEGER NOT NULL)")
        }
        val legacy=db.rawQuery("SELECT payload FROM state WHERE id=1",null).use { require(it.moveToFirst());AppData.fromJson(it.getString(0)) }
        val (base,status,settings)=split(legacy)
        writeAllNodes(db,base.nodes)
        if(oldVersion==1) {
            status.forEach { (id,value) -> writeStatus(db,id,value,1L) }
            db.execSQL("UPDATE state SET status_revision=1 WHERE id=1")
        } else {
            val curStatusRev=db.rawQuery("SELECT status_revision FROM state WHERE id=1",null).use { it.moveToFirst();it.getLong(0) }
            db.execSQL("UPDATE node_status SET revision=?",arrayOf(curStatusRev))
        }
        val metaOnly=base.copy(nodes=emptyList(),settings=emptyMap())
        if(oldVersion in 1..2) {
            val revision=db.rawQuery("SELECT kv_revision FROM state WHERE id=1",null).use { it.moveToFirst();it.getLong(0)+1 }
            // Existing kv values (including tombstones) are authoritative in v2.
            val existing=db.rawQuery("SELECT key FROM kv",null).use { c -> buildSet {while(c.moveToNext())add(c.getString(0))} }
            settings.filterKeys { it !in existing }.forEach { (key,value) -> writeKv(db,key,value,revision) }
            db.execSQL("UPDATE state SET payload=?,revision=revision+1,kv_revision=? WHERE id=1",arrayOf(metaOnly.toJson(),revision))
        } else {
            db.execSQL("UPDATE state SET payload=?,revision=revision+1 WHERE id=1",arrayOf(metaOnly.toJson()))
        }
    }
    private fun load(db:SQLiteDatabase,allowRepairWrite:Boolean=true):Cache {
        if(com.zane.zanebox.BuildConfig.DEBUG) android.util.Log.d("LinksStore","snapshot thread=${Thread.currentThread().name}")
        // Revisions are read before content: content can only be newer than its label, never older.
        val (revision,statusRevision,kvRevision,statusDeleteRevision)=db.rawQuery("SELECT revision,status_revision,kv_revision,status_delete_revision FROM state WHERE id=1",null).use {
            require(it.moveToFirst())
            longArrayOf(it.getLong(0),it.getLong(1),it.getLong(2),it.getLong(3))
        }.let { Quad(it[0],it[1],it[2],it[3]) }
        val old=cache
        if(old!=null && old.revision==revision && old.statusRevision==statusRevision && old.kvRevision==kvRevision && old.statusDeleteRevision==statusDeleteRevision) return old
        var loadedRevision=revision
        var repairedInMemory=false
        val base:AppData
        val reuseNodeMaps=old!=null && old.revision==revision
        if(reuseNodeMaps) {
            base=old!!.base
        } else {
            val raw=db.rawQuery("SELECT payload FROM state WHERE id=1",null).use { require(it.moveToFirst());it.getString(0) }
            val meta=AppData.fromJsonUnvalidated(raw)
            val loadedNodes=readAllNodes(db)
            val parsed=if(loadedNodes.isEmpty() && meta.nodes.isNotEmpty()) meta else meta.copy(nodes=loadedNodes)
            base=repairSocks(parsed)
            if(base!==parsed) {
                if(allowRepairWrite) {
                    syncNodesDiff(db,parsed.nodes,base.nodes)
                    db.execSQL("UPDATE state SET revision=revision+1 WHERE id=1")
                    loadedRevision++
                } else {
                    repairedInMemory=true
                }
            }
        }
        val status=if(old!=null && old.statusRevision==statusRevision && old.statusDeleteRevision==statusDeleteRevision) {
            old.status
        } else if(old!=null && old.statusDeleteRevision==statusDeleteRevision) {
            HashMap(old.status).also { map ->
                db.rawQuery("SELECT node_id,ping,status,tx,rx FROM node_status WHERE revision>?",arrayOf(old.statusRevision.toString())).use { c ->
                    while(c.moveToNext()) map[c.getLong(0)]=NodeState(c.getInt(1),c.getInt(2),c.getLong(3),c.getLong(4))
                }
            }
        } else {
            HashMap<Long,NodeState>().also { map ->
                db.rawQuery("SELECT node_id,ping,status,tx,rx FROM node_status",null).use { c ->
                    while(c.moveToNext()) map[c.getLong(0)]=NodeState(c.getInt(1),c.getInt(2),c.getLong(3),c.getLong(4))
                }
            }
        }
        val kv=if(old!=null && old.kvRevision==kvRevision) old.kv else HashMap(old?.kv ?: emptyMap()).also { map ->
            db.rawQuery("SELECT key,value FROM kv WHERE revision>?",arrayOf((old?.kvRevision ?: -1L).toString())).use { c ->
                while(c.moveToNext()) { if(c.isNull(1)) map.remove(c.getString(0)) else map[c.getString(0)]=c.getString(1) }
            }
        }
        // A repair can still roll back with its caller; do not cache its uncommitted revision.
        return Cache(
            loadedRevision,statusRevision,statusDeleteRevision,kvRevision,base,status,kv,
            cachedNodesById=if(reuseNodeMaps) old!!.nodesById else null,
            cachedNodeIndexById=if(reuseNodeMaps) old!!.nodeIndexById else null,
        ).also { if(loadedRevision==revision && !repairedInMemory) cache=it }
    }
    @Synchronized fun snapshot():AppData {
        val db=readableDatabase
        db.beginTransactionReadOnly()
        return try { load(db,allowRepairWrite=false).merged.also { db.setTransactionSuccessful() } } finally { db.endTransaction() }
    }
    /** Looks up a subset of nodes by ID using the cached [Cache.nodeIndexById] in O(ids.size). */
    @Synchronized fun snapshotNodesByIds(ids:Collection<Long>):Map<Long,Node> {
        if(ids.isEmpty()) return emptyMap()
        val db=readableDatabase
        db.beginTransactionReadOnly()
        val loaded=try { load(db,allowRepairWrite=false).also { db.setTransactionSuccessful() } } finally { db.endTransaction() }
        val nodes=loaded.merged.nodes
        val idxMap=loaded.nodeIndexById
        val out=HashMap<Long,Node>(ids.size * 4 / 3 + 1)
        for(id in ids) {
            val idx=idxMap[id] ?: continue
            if(idx in nodes.indices) out[id]=nodes[idx]
        }
        return out
    }
    /** Startup mode/boot flags do not need a complete AppData snapshot. Call off the main thread. */
    @Synchronized fun readSetting(key:String,default:String=""):String = readableDatabase.rawQuery("SELECT value FROM kv WHERE key=?",arrayOf(key)).use { if(it.moveToFirst() && !it.isNull(0)) it.getString(0) else default }
    @Synchronized fun reload():AppData {
        val db=readableDatabase
        db.beginTransactionReadOnly()
        val loaded=try { load(db,allowRepairWrite=false).also { db.setTransactionSuccessful() } } finally { db.endTransaction() }
        val merged=loaded.merged
        snapshotFlow.value=StoreSnapshot(merged,loaded.revision)
        state.value=merged
        return merged
    }
    @Synchronized fun update(transform:(AppData)->AppData):AppData {
        val db=writableDatabase;db.beginTransaction()
        val next:Cache
        try {
            val current=load(db)
            val rawTransformed=transform(current.merged)
            val structuralUnchanged=rawTransformed.nodes===current.merged.nodes &&
                rawTransformed.groups===current.merged.groups &&
                rawTransformed.rules===current.merged.rules &&
                rawTransformed.merges===current.merged.merges
            val derivedGroupsPresent=hasDerivedGroups(rawTransformed)
            val selectionChanged=rawTransformed.selectedNodeId!=current.merged.selectedNodeId ||
                rawTransformed.selectedGroupId!=current.merged.selectedGroupId
            val settingsOnly=structuralUnchanged && (!derivedGroupsPresent || !selectionChanged)
            if(settingsOnly) {
                validateSettingsOnly(rawTransformed)
                val kv=rawTransformed.settings
                var kvRevision=current.kvRevision
                if(kv!=current.kv) {
                    kvRevision++
                    current.kv.keys.filter { it !in kv }.forEach { writeKv(db,it,null,kvRevision) }
                    kv.forEach { (key,value) -> if(current.kv[key]!=value) writeKv(db,key,value,kvRevision) }
                    db.execSQL("UPDATE state SET kv_revision=? WHERE id=1",arrayOf(kvRevision))
                }
                db.setTransactionSuccessful()
                next=Cache(current.revision,current.statusRevision,current.statusDeleteRevision,kvRevision,current.base,current.status,kv,rawTransformed,current.nodesById,current.nodeIndexById)
            } else {
                val transformed=repairSocks(rawTransformed)
                var largest=0L
                transformed.nodes.forEach { if(it.id>largest) largest=it.id }
                transformed.groups.forEach { if(it.id>largest) largest=it.id }
                transformed.rules.forEach { if(it.id>largest) largest=it.id }
                transformed.merges.forEach { if(it.id>largest) largest=it.id }
                db.execSQL("UPDATE sequence SET value=MAX(value,?) WHERE id=1",arrayOf(largest))
                val synced=if(hasDerivedGroups(transformed)) {
                    transformed.syncDerivedChains(allocateId=this::nextId)
                } else {
                    transformed
                }
                val result=synced.validate(current.merged)
                val (base,status,kv)=split(result)
                var revision=current.revision
                var statusRevision=current.statusRevision
                var statusDeleteRevision=current.statusDeleteRevision
                var kvRevision=current.kvRevision
                val metaChanged=base.groups!=current.base.groups || base.rules!=current.base.rules || base.merges!=current.base.merges
                val nodesChanged=base.nodes!=current.base.nodes
                if(metaChanged || nodesChanged) {
                    revision++
                    if(nodesChanged) syncNodesDiff(db,current.base.nodes,base.nodes)
                    if(metaChanged) {
                        val metaOnly=base.copy(nodes=emptyList(),settings=emptyMap())
                        db.execSQL("UPDATE state SET payload=?,revision=? WHERE id=1",arrayOf(metaOnly.toJson(),revision))
                    } else {
                        db.execSQL("UPDATE state SET revision=? WHERE id=1",arrayOf(revision))
                    }
                }
                if(status!=current.status) {
                    statusRevision++
                    var deletedAny=false
                    current.status.keys.forEach { id ->
                        if(id !in status) {
                            db.delete("node_status","node_id=?",arrayOf(id.toString()))
                            deletedAny=true
                        }
                    }
                    status.forEach { (id,value) -> if(current.status[id]!=value) writeStatus(db,id,value,statusRevision) }
                    if(deletedAny) {
                        statusDeleteRevision++
                        db.execSQL("UPDATE state SET status_revision=?,status_delete_revision=? WHERE id=1",arrayOf(statusRevision,statusDeleteRevision))
                    } else {
                        db.execSQL("UPDATE state SET status_revision=? WHERE id=1",arrayOf(statusRevision))
                    }
                }
                if(kv!=current.kv) {
                    kvRevision++
                    current.kv.keys.filter { it !in kv }.forEach { writeKv(db,it,null,kvRevision) }
                    kv.forEach { (key,value) -> if(current.kv[key]!=value) writeKv(db,key,value,kvRevision) }
                    db.execSQL("UPDATE state SET kv_revision=? WHERE id=1",arrayOf(kvRevision))
                }
                db.setTransactionSuccessful()
                next=Cache(revision,statusRevision,statusDeleteRevision,kvRevision,base,status,kv,result)
            }
        } finally { db.endTransaction() }
        cache=next
        val merged=next.merged
        snapshotFlow.value=StoreSnapshot(merged,next.revision)
        state.value=merged
        return merged
    }
    fun replace(data:AppData):AppData = update { data }
    /** Automatic results retain the pre-test sort ping in kv; manual results release it. Both commit atomically. */
    @Synchronized fun updateNodeStatus(
        updates:List<NodeStatusUpdate>,
        preserveSort:Boolean=false,
        validate:(AppData,NodeStatusUpdate)->Boolean={_,_->true},
        expand:(AppData,List<NodeStatusUpdate>)->List<NodeStatusUpdate> = {_,valid->valid},
        onRejected:(NodeStatusUpdate)->Unit={},
    ):Int {
        if(updates.isEmpty()) return 0
        val db=writableDatabase;db.beginTransaction()
        var next:Cache?=null;var changed=0
        try {
            val current=load(db)
            val nodes=current.nodesById
            val status=HashMap(current.status)
            val kv=HashMap(current.kv)
            val valid=ArrayList<NodeStatusUpdate>(updates.size)
            for(update in updates) {
                if(nodes[update.id]?.outbound==update.outbound && validate(current.merged,update)) {
                    valid.add(update)
                } else {
                    onRejected(update)
                }
            }
            val effective=if(valid.isEmpty()) emptyList() else expand(current.merged,valid)
            val nextStatusRev=current.statusRevision+1
            var deletedAny=false
            val changedNodes=HashMap<Long,NodeState>()
            effective.forEach { update ->
                if(nodes[update.id]?.outbound!=update.outbound) return@forEach
                val previous=status[update.id] ?: DEFAULT
                val value=previous.copy(ping=update.ping,status=update.status)
                val sortKey="sort_ping_${update.id}"
                if(preserveSort) { if(value!=previous && sortKey !in kv) kv[sortKey]=previous.ping.toString() }
                else kv.remove(sortKey)
                if(value==previous) return@forEach
                if(value==DEFAULT) {
                    status.remove(update.id)
                    db.delete("node_status","node_id=?",arrayOf(update.id.toString()))
                    deletedAny=true
                } else {
                    status[update.id]=value
                    writeStatus(db,update.id,value,nextStatusRev)
                }
                changedNodes[update.id]=value
                changed++
            }
            var statusRevision=current.statusRevision
            var statusDeleteRevision=current.statusDeleteRevision
            var kvRevision=current.kvRevision
            if(changed>0) {
                statusRevision=nextStatusRev
                if(deletedAny) {
                    statusDeleteRevision++
                    db.execSQL("UPDATE state SET status_revision=?,status_delete_revision=? WHERE id=1",arrayOf(statusRevision,statusDeleteRevision))
                } else {
                    db.execSQL("UPDATE state SET status_revision=? WHERE id=1",arrayOf(statusRevision))
                }
            }
            if(kv!=current.kv) {
                kvRevision++
                current.kv.keys.filter { it !in kv }.forEach { writeKv(db,it,null,kvRevision) }
                kv.forEach { (key,value) -> if(current.kv[key]!=value) writeKv(db,key,value,kvRevision) }
                db.execSQL("UPDATE state SET kv_revision=? WHERE id=1",arrayOf(kvRevision))
            }
            if(changed>0 || kvRevision!=current.kvRevision) {
                val updatedMerged=if(changed>0) {
                    val mergedNodes=ArrayList(current.merged.nodes)
                    val idxMap=current.nodeIndexById
                    changedNodes.forEach { (id,st) ->
                        val idx=idxMap[id] ?: return@forEach
                        val cur=mergedNodes[idx]
                        mergedNodes[idx]=cur.copy(ping=st.ping,status=st.status,tx=st.tx,rx=st.rx)
                    }
                    current.merged.copy(nodes=mergedNodes,settings=if(kv.isEmpty()) current.base.settings else current.base.settings+kv)
                } else {
                    current.merged.copy(settings=if(kv.isEmpty()) current.base.settings else current.base.settings+kv)
                }
                next=Cache(current.revision,statusRevision,statusDeleteRevision,kvRevision,current.base,status,kv,updatedMerged,current.nodesById,current.nodeIndexById)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        next?.let { publish(it) }
        return changed
    }
    /** Cold settings (counters, rule lists, legacy blobs) are written without re-serializing the main payload. */
    @Synchronized fun putSetting(key:String,value:String) {
        val db=writableDatabase;db.beginTransaction()
        var next:Cache?=null
        try {
            val current=load(db)
            if(current.kv[key]!=value) {
                val revision=current.kvRevision+1
                writeKv(db,key,value,revision);db.execSQL("UPDATE state SET kv_revision=? WHERE id=1",arrayOf(revision))
                val nextKv=current.kv+(key to value)
                val nextMerged=current.merged.copy(settings=current.base.settings+nextKv)
                next=Cache(current.revision,current.statusRevision,current.statusDeleteRevision,revision,current.base,current.status,nextKv,nextMerged,current.nodesById,current.nodeIndexById)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        next?.let { publish(it) }
    }
    private fun publish(next:Cache) {
        cache=next
        if(state.subscriptionCount.value>0 || snapshotFlow.subscriptionCount.value>0) {
            val merged=next.merged
            snapshotFlow.value=StoreSnapshot(merged,next.revision)
            state.value=merged
        }
    }
    @Synchronized fun nextId():Long = nextIds(1).first
    /** Allocates [count] contiguous IDs in a single SQLite transaction. */
    @Synchronized fun nextIds(count:Int):LongRange {
        require(count>0) { "count must be positive" }
        val db=writableDatabase;db.beginTransaction()
        try {
            db.execSQL("UPDATE sequence SET value=value+? WHERE id=1",arrayOf(count))
            val end=db.rawQuery("SELECT value FROM sequence WHERE id=1",null).use { require(it.moveToFirst());it.getLong(0) }
            db.setTransactionSuccessful()
            return (end-count+1)..end
        } finally { db.endTransaction() }
    }
    private data class Quad(val revision:Long,val statusRevision:Long,val kvRevision:Long,val statusDeleteRevision:Long)
    private companion object {
        val DEFAULT=NodeState()
        fun readAllNodes(db:SQLiteDatabase):List<Node> {
            return db.rawQuery("SELECT id,group_id,name,outbound,share_link,ord,metadata FROM nodes ORDER BY seq",null).use { c ->
                val out=ArrayList<Node>(c.count.coerceAtLeast(0))
                while(c.moveToNext()) {
                    out.add(Node(
                        id=c.getLong(0),
                        groupId=c.getLong(1),
                        name=c.getString(2),
                        outbound=c.getString(3),
                        shareLink=c.getString(4),
                        order=c.getInt(5),
                        metadata=c.getString(6),
                    ))
                }
                out
            }
        }
        fun writeAllNodes(db:SQLiteDatabase,nodes:List<Node>) {
            db.delete("nodes",null,null)
            if(nodes.isEmpty()) return
            val stmt=db.compileStatement("INSERT INTO nodes(id,group_id,name,outbound,share_link,ord,metadata,seq) VALUES(?,?,?,?,?,?,?,?)")
            try {
                nodes.forEachIndexed { seq,n ->
                    stmt.clearBindings()
                    stmt.bindLong(1,n.id)
                    stmt.bindLong(2,n.groupId)
                    stmt.bindString(3,n.name)
                    stmt.bindString(4,n.outbound)
                    stmt.bindString(5,n.shareLink)
                    stmt.bindLong(6,n.order.toLong())
                    stmt.bindString(7,n.metadata)
                    stmt.bindLong(8,seq.toLong())
                    stmt.executeInsert()
                }
            } finally { stmt.close() }
        }
        fun syncNodesDiff(db:SQLiteDatabase,previous:List<Node>,next:List<Node>) {
            if(previous.isEmpty()) { writeAllNodes(db,next);return }
            if(next.isEmpty()) { db.delete("nodes",null,null);return }
            val prevById=HashMap<Long,Pair<Node,Int>>(previous.size * 4 / 3 + 1)
            previous.forEachIndexed { seq,n -> prevById[n.id]=n to seq }
            val nextIds=HashSet<Long>(next.size * 4 / 3 + 1)
            next.forEach { nextIds.add(it.id) }
            val delStmt=db.compileStatement("DELETE FROM nodes WHERE id=?")
            try {
                previous.forEach { n ->
                    if(n.id !in nextIds) {
                        delStmt.clearBindings()
                        delStmt.bindLong(1,n.id)
                        delStmt.executeUpdateDelete()
                    }
                }
            } finally { delStmt.close() }
            val upsertStmt=db.compileStatement("INSERT OR REPLACE INTO nodes(id,group_id,name,outbound,share_link,ord,metadata,seq) VALUES(?,?,?,?,?,?,?,?)")
            try {
                next.forEachIndexed { seq,n ->
                    val old=prevById[n.id]
                    if(old==null || old.second!=seq || old.first!=n) {
                        upsertStmt.clearBindings()
                        upsertStmt.bindLong(1,n.id)
                        upsertStmt.bindLong(2,n.groupId)
                        upsertStmt.bindString(3,n.name)
                        upsertStmt.bindString(4,n.outbound)
                        upsertStmt.bindString(5,n.shareLink)
                        upsertStmt.bindLong(6,n.order.toLong())
                        upsertStmt.bindString(7,n.metadata)
                        upsertStmt.bindLong(8,seq.toLong())
                        upsertStmt.executeInsert()
                    }
                }
            } finally { upsertStmt.close() }
        }
        fun hasDerivedGroups(data:AppData):Boolean = data.groups.any { g ->
            val trimmed=g.options.trim()
            if(trimmed.isEmpty() || trimmed=="{}") false
            else runCatching { org.json.JSONObject(g.options).optLong("chainSourceGroupId",0L) > 0L }.getOrDefault(false)
        }
        fun validateSettingsOnly(data:AppData) {
            val selNode=data.selectedNodeId
            require(selNode==0L || data.nodes.any { it.id==selNode }) { "默认节点不存在" }
            val selGroup=data.selectedGroupId
            require(selGroup==0L || data.groups.any { it.id==selGroup }) { "默认节点组不存在" }
            val powerMode=data.setting("autoTestPowerMode")
            require(powerMode=="normal" || powerMode=="saving") { "自动测速模式无效" }
        }
        fun repairSocks(data:AppData):AppData {
            var changed=false
            val nodes=ArrayList<Node>(data.nodes.size)
            for(n in data.nodes) {
                val fixed=repairLegacySocksCredentials(n)
                if(fixed!==n && fixed!=n) changed=true
                nodes.add(fixed)
            }
            return if(changed) data.copy(nodes=nodes) else data
        }
        fun split(data:AppData):Triple<AppData,Map<Long,NodeState>,Map<String,String>> {
            val status=HashMap<Long,NodeState>()
            val nodes=data.nodes.map { n -> val value=NodeState(n.ping,n.status,n.tx,n.rx);if(value==DEFAULT) n else { status[n.id]=value;n.copy(ping=-1,status=0,tx=0,rx=0) } }
            return Triple(data.copy(nodes=nodes,settings=emptyMap()),status,data.settings)
        }
        fun merge(base:AppData,status:Map<Long,NodeState>,kv:Map<String,String>):AppData = base.copy(
            nodes=if(status.isEmpty()) base.nodes else base.nodes.map { n -> status[n.id]?.let { n.copy(ping=it.ping,status=it.status,tx=it.tx,rx=it.rx) } ?: n },
            settings=if(kv.isEmpty()) base.settings else base.settings+kv)
        fun writeStatus(db:SQLiteDatabase,id:Long,value:NodeState,revision:Long) {
            db.insertWithOnConflict("node_status",null,ContentValues().apply { put("node_id",id);put("ping",value.ping);put("status",value.status);put("tx",value.tx);put("rx",value.rx);put("revision",revision) },SQLiteDatabase.CONFLICT_REPLACE)
        }
        fun writeKv(db:SQLiteDatabase,key:String,value:String?,revision:Long) {
            db.insertWithOnConflict("kv",null,ContentValues().apply { put("key",key);if(value==null) putNull("value") else put("value",value);put("revision",revision) },SQLiteDatabase.CONFLICT_REPLACE)
        }
    }
}
