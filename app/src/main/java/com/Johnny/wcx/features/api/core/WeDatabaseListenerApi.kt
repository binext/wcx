package com.Johnny.wcx.features.api.core

import android.annotation.SuppressLint
import android.content.ContentValues
import com.tencent.wcdb.database.SQLiteDatabase
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.toClass
import com.Johnny.wcx.constants.Preferences
import com.Johnny.wcx.constants.WeChatVersions
import com.Johnny.wcx.features.core.ApiFeature
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.utils.HostInfo
import com.Johnny.wcx.utils.WeLogger
import java.util.concurrent.CopyOnWriteArrayList

@SuppressLint("DiscouragedApi")
@Feature(name = "数据库监听服务", categories = ["API"], description = "提供数据库插入、更新与查询监听能力")
object WeDatabaseListenerApi : ApiFeature() {

    fun interface IInsertListener {
        fun onInsert(table: String, values: ContentValues)
    }

    fun interface IUpdateListener {
        fun onUpdate(table: String, values: ContentValues, whereClause: String?, whereArgs: Array<String>?, conflictAlgorithm: Int)
    }

    fun interface IQueryListener {
        fun onQuery(sql: String): String?
    }

    /** 插入过滤器：返回 false 表示阻止本次插入（result 置为 -1）。 */
    fun interface IInsertFilter {
        fun allowInsert(table: String, values: ContentValues): Boolean
    }

    /** 删除过滤器：返回 false 表示阻止本次删除（result 置 0，行保留）。 */
    fun interface IDeleteFilter {
        fun allowDelete(table: String?, whereClause: String?, whereArgs: Array<String>?): Boolean
    }

    /**
     * 更新前置过滤器：允许**就地改写** values（不改调用流程、不取消本次更新）。
     *
     * 为什么需要它：8.0.80 删动态/删评论，除了 DELETE 行之外，还会把内容列
     * （SnsInfo.attrBuf / SnsComment.curActionBuf）update 成「已删除」的短值。
     * 只拦 DELETE 能保住行、保不住内容，重新进入时间线读到的就是空内容，等于没拦住。
     */
    fun interface IUpdateFilter {
        fun beforeUpdate(table: String, values: ContentValues, whereClause: String?, whereArgs: Array<String>?)
    }

    private const val TAG = "WeDatabaseListenerApi"

    private val WATCHED_SNS_INFO_KEYS = setOf(
        "attrBuf", "content", "sourceType", "localFlag", "likeFlag", "commentFlag", "snsId"
    )

    private val insertListeners = CopyOnWriteArrayList<IInsertListener>()
    private val updateListeners = CopyOnWriteArrayList<IUpdateListener>()
    private val queryListeners = CopyOnWriteArrayList<IQueryListener>()
    private val insertFilters = CopyOnWriteArrayList<IInsertFilter>()
    private val deleteFilters = CopyOnWriteArrayList<IDeleteFilter>()
    private val updateFilters = CopyOnWriteArrayList<IUpdateFilter>()

    /**
     * 最近一次 `insertWithOnConflict` 的数据库实例（insert hook 时捕获）。
     * 供需要写库的调用方复用（如会话行重建时取 wcdb SQLiteDatabase 实例）。
     */
    @Volatile
    var lastInsertDb: SQLiteDatabase? = null
        private set

    fun addListener(listener: Any) {
        if (listener is IInsertListener) {
            insertListeners.add(listener)
        }
        if (listener is IUpdateListener) {
            updateListeners.add(listener)
        }
        if (listener is IQueryListener) {
            queryListeners.add(listener)
        }
        if (listener is IInsertFilter) {
            insertFilters.add(listener)
        }
        if (listener is IDeleteFilter) {
            deleteFilters.add(listener)
        }
        if (listener is IUpdateFilter) {
            updateFilters.add(listener)
        }
    }

    fun removeListener(listener: Any) {
        if (listener is IInsertListener) {
            insertListeners.remove(listener)
        }
        if (listener is IUpdateListener) {
            updateListeners.remove(listener)
        }
        if (listener is IQueryListener) {
            queryListeners.remove(listener)
        }
        if (listener is IInsertFilter) {
            insertFilters.remove(listener)
        }
        if (listener is IDeleteFilter) {
            deleteFilters.remove(listener)
        }
        if (listener is IUpdateFilter) {
            updateFilters.remove(listener)
        }
    }

    override fun onEnable() {
        // 逐步隔离：任一步骤解析失败都不应让整个「数据库监听服务」装挂失败
        // （否则所有依赖 IQueryListener 的功能——如隐藏联系人的通讯录/标签/搜索过滤——会一并失效）
        runCatching { hookDatabaseInsert() }.onFailure { WeLogger.e(TAG, "hookDatabaseInsert failed", it) }
        runCatching { hookDatabaseUpdate() }.onFailure { WeLogger.e(TAG, "hookDatabaseUpdate failed", it) }
        runCatching { hookDatabaseQuery() }.onFailure { WeLogger.e(TAG, "hookDatabaseQuery failed", it) }
        runCatching { hookDatabaseDelete() }.onFailure { WeLogger.e(TAG, "hookDatabaseDelete failed", it) }
        runCatching { hookDatabaseExecSql() }.onFailure { WeLogger.e(TAG, "hookDatabaseExecSql failed", it) }
    }

    override fun onDisable() {
        insertListeners.clear()
        updateListeners.clear()
        insertFilters.clear()
        deleteFilters.clear()
        updateFilters.clear()
        queryListeners.clear()
    }

    // ==================== 私有辅助方法 ====================

    private fun formatArgs(args: Array<out Any?>): String {
        return args.mapIndexed { index, arg ->
            "arg[$index](${arg?.javaClass?.simpleName ?: "null"})=$arg"
        }.joinToString(", ")
    }

    private fun logWithStack(
        methodName: String,
        table: String,
        args: Array<out Any?>,
        result: Any? = null
    ) {
        if (!Preferences.verboseLog) return

        val argsInfo = formatArgs(args)
        val resultStr = if (result != null) ", result=$result" else ""
        val stackStr = ", stack=${WeLogger.currentStackTrace}"

        WeLogger.logChunkedD(TAG, "[$methodName] table=$table$resultStr, args=[$argsInfo]$stackStr")
    }

    // ==================== Insert Hook ====================

    private fun hookDatabaseInsert() {
        val insertMethod = runCatching {
            SQLiteDatabase::class.reflekt()
                .firstMethodOrNull {
                    name = "insertWithOnConflict"
                    parameters(String::class, String::class, ContentValues::class, Int::class)
                }
        }.getOrNull()
        if (insertMethod == null) {
            WeLogger.w(TAG, "insertWithOnConflict 未解析，插入监听不可用")
            return
        }
        // before：允许 IInsertFilter 阻止插入
        insertMethod.hookBefore {
            try {
                if (insertFilters.isEmpty()) return@hookBefore

                val table = args[0] as String
                val values = args[2] as ContentValues

                for (filter in insertFilters) {
                    if (!filter.allowInsert(table, values)) {
                        result = -1L
                        WeLogger.i(TAG, "insert blocked by filter: table=$table")
                        break
                    }
                }
            } catch (e: Throwable) {
                WeLogger.e(TAG, "Insert filter dispatch failed", e)
            }
        }
        // after：原逻辑（记录 db 实例 + 通知插入监听）
        insertMethod.hookAfter {
            lastInsertDb = thisObject as? SQLiteDatabase
            try {
                if (insertListeners.isEmpty()) return@hookAfter

                val table = args[0] as String
                val values = args[2] as ContentValues

                logWithStack("Insert", table, args, result)
                insertListeners.forEach { it.onInsert(table, values) }
            } catch (e: Throwable) {
                WeLogger.e(TAG, "Insert dispatch failed", e)
            }
        }
    }

    // ==================== Delete Hook ====================

    /**
     * 别人删朋友圈、删评论时，微信是把 SnsInfo 行直接 DELETE（不是 update），
     * 所以只监听 update 的「朋友圈防撤回」一直是空转。
     */
    private fun hookDatabaseDelete() {
        listOf(
            "com.tencent.wcdb.compat.SQLiteDatabase", "com.tencent.wcdb.database.SQLiteDatabase"
        ).forEach { className ->
            val deleteMethod = runCatching {
                className.toClass().reflekt()
                    .firstMethodOrNull {
                        name = "delete"
                        parameters(String::class, String::class, Array<String>::class)
                    }
            }.getOrNull()
            if (deleteMethod == null) {
                WeLogger.w(TAG, "delete 未解析（$className），删除拦截不可用")
                return@forEach
            }
            deleteMethod.hookBefore {
                try {
                    val auditTable = args.getOrNull(0) as? String
                    logAuditOnce(auditTable)
                    if (deleteFilters.isEmpty()) return@hookBefore
                    val table = args[0] as? String
                    val whereClause = args[1] as? String
                    @Suppress("UNCHECKED_CAST")
                    val whereArgs = args[2] as? Array<String>
                    var blocked = false
                    for (filter in deleteFilters) {
                        if (!filter.allowDelete(table, whereClause, whereArgs)) {
                            result = 0
                            blocked = true
                            WeLogger.i(TAG, "delete blocked: table=$table where=$whereClause args=${whereArgs?.joinToString()}")
                            break
                        }
                    }
                    // 放行也要留痕：v352 上「拦不住」的现场全是「根本没进这条路径」，
                    // 没有放行日志就无法区分「没走 delete()」和「走了但被 ThreadLocal 丢了」。
                    if (!blocked && table != null && isSnsTable(table)) {
                        WeLogger.i(
                            TAG,
                            "delete allowed: table=$table thread=${Thread.currentThread().name} " +
                                "where=$whereClause args=${whereArgs?.joinToString()}"
                        )
                    }
                } catch (e: Throwable) {
                    WeLogger.e(TAG, "delete filter dispatch failed", e)
                }
            }
            WeLogger.i(TAG, "delete hook installed on $className")
        }
    }

    // ==================== execSQL 审计 ====================

    @Volatile
    private var execSqlOverloadCount = 0

    @Volatile
    private var auditLogged = false

    /**
     * 启动自检。
     *
     * 之前的 enable 日志（`enabling: 评论删除拦截`、`delete hook installed`）在用户导出的日志里
     * 一条都没出现，导致「hook 没装上」和「装上了但没命中」永远分不开。这里挂在第一次 delete
     * 调用上——那时日志系统一定已经在工作，这行必然落盘。
     */
    private fun logAuditOnce(table: String?) {
        if (auditLogged) return
        auditLogged = true
        WeLogger.i(
            TAG,
            "db audit: deleteHook=installed execSqlOverloads=$execSqlOverloadCount firstTable=$table " +
                "filters=${deleteFilters.size}"
        )
    }

    private fun isSnsTable(table: String): Boolean {
        val t = table.lowercase()
        return t == "snsinfo" || t == "snscomment"
    }

    /** 从 "delete from SnsInfo where ..." 里截出 where 子句（不含 where 本身）。 */
    private fun extractWhereClause(sql: String): String? {
        val idx = sql.lowercase().indexOf(" where ")
        if (idx < 0) return null
        return sql.substring(idx + 7).trim()
    }

    /** execSQL(sql, bindArgs) 的绑定参数：从第 2 个参数起找第一个数组。 */
    private fun extractBindArgs(args: Array<Any?>): Array<String>? {
        for (i in 1 until args.size) {
            val v = args[i]
            if (v is Array<*>) return v.map { it?.toString().orEmpty() }.toTypedArray()
        }
        return null
    }

    /**
     * 兜住绕过 delete() 的删除通道。
     *
     * v352 的评论拦不住：现场日志里 delete() 与两个 SnsSqliteDB.execSQL 重载的痕迹一次都没有，
     * 说明微信删行用的既不是 delete()，也不是我们假设的那两个重载。这里把 wcdb SQLiteDatabase
     * 上所有 execSQL 重载都挂上：SQL 里出现 delete from SnsInfo / SnsComment 就记录一行；
     * 过滤器判「要拦」时把语句改写成 where 0（等价于删 0 行）。
     */
    private fun hookDatabaseExecSql() {
        listOf(
            "com.tencent.wcdb.compat.SQLiteDatabase", "com.tencent.wcdb.database.SQLiteDatabase"
        ).forEach { className ->
            val clazz = runCatching { className.toClass() }.getOrNull()
            if (clazz == null) {
                WeLogger.w(TAG, "execSQL 类未解析（$className）")
                return@forEach
            }
            val methods = clazz.declaredMethods.filter { it.name == "execSQL" }
            execSqlOverloadCount += methods.size
            WeLogger.i(TAG, "execSQL 重载 $className: ${methods.size} 个")
            methods.forEach { m ->
                runCatching {
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            runCatching { auditExecSql(param) }
                                .onFailure { WeLogger.e(TAG, "execSQL audit failed", it) }
                        }
                    })
                }.onFailure { WeLogger.w(TAG, "execSQL hook 失败: ${m.parameterTypes.size} 参数, ${it.message}") }
            }
        }
    }

    private fun auditExecSql(param: XC_MethodHook.MethodHookParam) {
        val sql = param.args.getOrNull(0) as? String ?: return
        val lower = sql.lowercase()
        if (!lower.contains("delete from snsinfo") && !lower.contains("delete from snscomment")) return
        val table = if (lower.contains("delete from snscomment")) "SnsComment" else "SnsInfo"
        val whereClause = extractWhereClause(sql)
        val bindArgs = extractBindArgs(param.args)
        var blocked = false
        for (filter in deleteFilters) {
            if (!filter.allowDelete(table, whereClause, bindArgs)) {
                blocked = true
                break
            }
        }
        WeLogger.i(
            TAG,
            "raw delete sql: table=$table blocked=$blocked thread=${Thread.currentThread().name} " +
                "where=$whereClause args=${bindArgs?.joinToString()} sql=${sql.take(140)}"
        )
        if (blocked) {
            param.args[0] = "delete from $table where 0"
            WeLogger.i(TAG, "raw delete sql 改写拦截: $table")
        }
    }

    // ==================== Update Hook ====================

    private fun hookDatabaseUpdate() {
        listOf(
            "com.tencent.wcdb.compat.SQLiteDatabase", "com.tencent.wcdb.database.SQLiteDatabase"
        ).forEach { className ->
            val updateMethod = runCatching {
                className.toClass().reflekt()
                    .firstMethodOrNull {
                        name = "updateWithOnConflict"
                        parameters(
                            String::class,
                            ContentValues::class,
                            String::class,
                            Array<String>::class,
                            Int::class
                        )
                    }
            }.getOrNull()
            if (updateMethod == null) {
                WeLogger.w(TAG, "updateWithOnConflict 未解析（$className），该库更新监听不可用")
                return@forEach
            }
            updateMethod.hookBefore {
                    try {
                        if (updateListeners.isEmpty() && updateFilters.isEmpty()) return@hookBefore

                        val table = args[0] as String
                        val values = args[1] as ContentValues
                        val whereClause = args[2] as String?

                        @Suppress("UNCHECKED_CAST")
                        val whereArgs = args[3] as Array<String>?
                        val conflictAlgorithm = args[4] as Int

                        logWithStack("Update", table, args)

                        // 先让过滤器有机会回填被改写的列，后面的监听者/日志看到的就是修正后的 values。
                        if (updateFilters.isNotEmpty()) {
                            updateFilters.forEach { filter ->
                                runCatching { filter.beforeUpdate(table, values, whereClause, whereArgs) }
                                    .onFailure { WeLogger.e(TAG, "update filter failed", it) }
                            }
                        }

                        // 删动态/删评论也可能不走 DELETE，而是把内容列 update 成空。
                        // 只记关键表与关键列，避免时间线刷新时刷屏。
                        val keys = values.keySet()
                        val interesting =
                            (table.equals("SnsComment", ignoreCase = true)) ||
                                (table.equals("SnsInfo", ignoreCase = true) &&
                                    keys.any { it in WATCHED_SNS_INFO_KEYS })
                        if (interesting) {
                            WeLogger.i(
                                TAG,
                                "update dispatch: table=$table keys=$keys thread=${Thread.currentThread().name} " +
                                    "where=$whereClause args=${whereArgs?.joinToString()}"
                            )
                        }

                        updateListeners.forEach { it.onUpdate(table, values, whereClause, whereArgs, conflictAlgorithm) }
                    } catch (e: Throwable) {
                        WeLogger.e(TAG, "update dispatch failed", e)
                    }
                }
        }
    }

    // ==================== Query Hook ====================

    private fun hookDatabaseQuery() {
        val isPlay = HostInfo.isHostGooglePlay
        val version = HostInfo.versionCode
        val isNewVersion = !isPlay && version >= WeChatVersions.MM_8_0_43 || isPlay && version >= WeChatVersions.MM_8_0_48_PLAY

        if (isNewVersion) {
            hookNewQueryMethod()
        } else {
            hookOldQueryMethod()
        }
    }

    private fun hookNewQueryMethod() {
        val queryMethod = runCatching {
            com.tencent.wcdb.compat.SQLiteDatabase::class.reflekt()
                .firstMethodOrNull {
                    name = "rawQuery"
                    parameters(String::class, Array<Any>::class)
                }
        }.getOrNull()
        if (queryMethod == null) {
            WeLogger.w(TAG, "rawQuery 未解析（新版本路径），查询监听不可用")
            return
        }
        queryMethod.hookBefore {
                try {
                    if (queryListeners.isEmpty()) return@hookBefore

                    val sql = args[0] as? String ?: return@hookBefore
                    var currentSql = sql

                    logWithStack("rawQuery", "N/A", args)

                    queryListeners.forEach { listener ->
                        listener.onQuery(currentSql)?.let { currentSql = it }
                    }

                    if (currentSql != sql) {
                        args[0] = currentSql
                        if (Preferences.verboseLog)
                            WeLogger.d(
                                TAG,
                                "[rawQuery] SQL modified: $sql -> $currentSql, stack=${WeLogger.currentStackTrace}"
                            )
                    }
                } catch (e: Throwable) {
                    WeLogger.e(TAG, "New version query dispatch failed", e)
                }
            }
    }

    private fun hookOldQueryMethod() {
        val queryMethod = runCatching {
            SQLiteDatabase::class.reflekt().firstMethodOrNull {
                name = "rawQueryWithFactory"
                parameterCount = 5
            }
        }.getOrNull()
        if (queryMethod == null) {
            WeLogger.w(TAG, "rawQueryWithFactory 未解析（旧版本路径），查询监听不可用")
            return
        }
        queryMethod.hookBefore {
            try {
                if (queryListeners.isEmpty()) return@hookBefore

                val sql = args[1] as? String ?: return@hookBefore
                var currentSql = sql

                logWithStack(
                    "rawQueryWithFactory",
                    args[3] as? String ?: "N/A",
                    args
                )

                queryListeners.forEach { listener ->
                    listener.onQuery(currentSql)?.let { currentSql = it }
                }

                if (currentSql != sql) {
                    args[1] = currentSql
                    if (Preferences.verboseLog)
                        WeLogger.d(
                            TAG,
                            "[rawQueryWithFactory] SQL modified: $sql -> $currentSql, stack=${WeLogger.currentStackTrace}"
                        )
                }
            } catch (e: Throwable) {
                WeLogger.e(TAG, "Old version query dispatch failed", e)
            }
        }
    }
}
