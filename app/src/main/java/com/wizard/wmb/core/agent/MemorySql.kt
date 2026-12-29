package com.wizard.wmb.core.agent

import java.util.Locale

/**
 * 记忆库 SQL 生成器。
 *
 * 把作用域过滤、写入合并、更新/合并/取代/归档、级联清理与全局提升审批队列集中在这里，
 * 便于宿主执行与单测直接校验 SQL 的作用域条件。
 */
object MemorySql {

    /** 受管记忆表清单；schema 只读查询只覆盖这两张表 */
    val MEMORY_TABLES = listOf("wizard_memories", "wizard_memory_promotions")

    private fun lit(value: String): String = "'" + value.replace("'", "''") + "'"

    /** 当前工作区/对话可见（包含全局）的作用域条件；只允许操作当前上下文看得到的记忆 */
    private fun visibleCondition(workspaceId: String, conversationId: String): String {
        val ws = lit(workspaceId)
        val convPart = if (conversationId.isBlank()) {
            ""
        } else {
            " OR (scope = 'conversation' AND scope_key = ${lit(conversationId)} AND parent_workspace_id = $ws)"
        }
        return "(scope = 'global' OR (scope = 'workspace' AND scope_key = $ws)$convPart)"
    }

    /** 两张记忆表的列定义：类型、可空性、默认值与用户自定义类型 */
    fun schemaColumns(): String {
        val tables = MEMORY_TABLES.joinToString(", ") { lit(it) }
        return "SELECT c.table_name, c.column_name, c.data_type, c.is_nullable, " +
            "COALESCE(c.column_default, ''), c.udt_name " +
            "FROM information_schema.columns c " +
            "WHERE c.table_name IN ($tables) " +
            "ORDER BY c.table_name, c.ordinal_position;"
    }

    /** 两张记忆表上的索引定义 */
    fun schemaIndexes(): String {
        val tables = MEMORY_TABLES.joinToString(", ") { lit(it) }
        return "SELECT i.tablename, i.indexname, i.indexdef FROM pg_indexes i " +
            "WHERE i.tablename IN ($tables) ORDER BY i.tablename, i.indexname;"
    }

    /** 数据库已安装扩展及版本，用于确认 pgvector 可用 */
    fun schemaExtensions(): String =
        "SELECT e.extname, e.extversion FROM pg_extension e ORDER BY e.extname;"

    /** 向量列的类型修饰值，用于解析向量维度（typmod = 维度 + 4） */
    fun schemaVectorColumns(): String {
        val tables = MEMORY_TABLES.joinToString(", ") { lit(it) }
        return "SELECT t.relname, a.attname, a.atttypmod FROM pg_attribute a " +
            "JOIN pg_class t ON t.oid = a.attrelid " +
            "WHERE t.relname IN ($tables) AND NOT a.attisdropped " +
            "AND a.atttypid = 'vector'::regtype ORDER BY t.relname, a.attname;"
    }

    private fun cleanContent(content: String): String =
        "replace(replace(replace(content, E'\\t', ' '), chr(10), ' '), chr(13), ' ')"

    /**
     * 单条记忆写入：只在同一作用域内按指纹或高相似度合并强化，否则插入新记录。
     *
     * 注意：这里不做矛盾结论覆盖，新的矛盾结论必须走 [update]/[supersede]；
     * 普通 store 命中近似项时保留信息更长的一条并提升重要度，避免把旧事实直接覆盖丢失。
     */
    fun store(
        text: String,
        kind: String,
        importance: Double,
        workspaceId: String,
        scope: MemoryScope,
        scopeKey: String,
        parentWorkspaceId: String = "",
        promotedFrom: String = "",
    ): String {
        val litText = lit(text)
        val keyLit = lit(scopeKey)
        val parentLit = lit(parentWorkspaceId)
        val promotedLit = lit(promotedFrom)
        val workspaceLit = lit(workspaceId)
        val vec = MemoryVector.literal(text)
        val hash = MemoryRanking.contentHash(text)
        val imp = String.format(Locale.US, "%.3f", importance.coerceIn(0.1, 1.0))
        val scopeLit = lit(scope.wire)
        val kindLit = lit(kind)
        return """
            WITH candidate AS (
              SELECT id, sim FROM (
                (SELECT id, (1 - (embedding <=> '$vec'::vector))::float8 AS sim
                   FROM wizard_memories
                  WHERE active AND scope = $scopeLit AND scope_key = $keyLit
                  ORDER BY embedding <=> '$vec'::vector LIMIT 3)
                UNION
                (SELECT id, 1.0::float8 AS sim FROM wizard_memories
                  WHERE active AND scope = $scopeLit AND scope_key = $keyLit AND content_hash = '$hash' LIMIT 1)
              ) c LIMIT 4
            ),
            updated AS (
              UPDATE wizard_memories m
                 SET content = CASE WHEN char_length($litText) > char_length(m.content) THEN $litText ELSE m.content END,
                     embedding = CASE WHEN char_length($litText) > char_length(m.content) THEN '$vec'::vector ELSE m.embedding END,
                     content_hash = CASE WHEN char_length($litText) > char_length(m.content) THEN '$hash' ELSE m.content_hash END,
                     kind = CASE WHEN char_length($litText) > char_length(m.content) THEN $kindLit ELSE m.kind END,
                     importance = LEAST(1.0, GREATEST(m.importance, $imp) + 0.05),
                     promoted_from = CASE WHEN $promotedLit <> '' THEN $promotedLit ELSE m.promoted_from END,
                     active = TRUE,
                     status = 'active',
                     access_count = m.access_count + 1,
                     last_accessed = now(),
                     updated_at = now()
                FROM candidate c
               WHERE m.id = c.id AND (m.content_hash = '$hash' OR c.sim >= 0.94)
            RETURNING m.id
            ),
            inserted AS (
              INSERT INTO wizard_memories(
                content, embedding, kind, importance, content_hash, workspace_id,
                scope, scope_key, parent_workspace_id, promoted_from, active, status
              )
              SELECT $litText, '$vec'::vector, $kindLit, $imp, '$hash', $workspaceLit,
                     $scopeLit, $keyLit, NULLIF($parentLit, ''), $promotedLit, TRUE, 'active'
               WHERE NOT EXISTS (SELECT 1 FROM updated)
            RETURNING id
            )
            SELECT id || E'\t' || 'merged' AS info FROM updated
            UNION ALL
            SELECT id || E'\t' || 'inserted' AS info FROM inserted;
        """.trimIndent()
    }

    /** 读取一条在当前上下文可见的记忆（含非 active 状态，用于更新前校验与联想追溯） */
    fun record(id: Long, workspaceId: String, conversationId: String): String =
        "SELECT id, scope, scope_key, COALESCE(parent_workspace_id, ''), kind, " +
            "round(importance::numeric, 2), COALESCE(promoted_from, ''), active, COALESCE(status, 'active'), " +
            "COALESCE(superseded_by, 0), COALESCE(merged_from, ''), COALESCE(version, 1), " +
            "round((extract(epoch from COALESCE(updated_at, created_at)) * 1000)::numeric)::bigint, " +
            "${cleanContent("content")} FROM wizard_memories WHERE id = $id AND " +
            visibleCondition(workspaceId, conversationId) + " LIMIT 1;"

    /** 更新单条记忆，保留原编号并递增版本号；只允许当前上下文可见的 active 记忆 */
    fun update(
        id: Long,
        text: String,
        kind: String,
        importance: Double,
        reason: String,
        workspaceId: String,
        conversationId: String,
    ): String {
        val vec = MemoryVector.literal(text)
        val hash = MemoryRanking.contentHash(text)
        val imp = String.format(Locale.US, "%.3f", importance.coerceIn(0.1, 1.0))
        return """
            UPDATE wizard_memories
               SET content = ${lit(text)},
                   embedding = '$vec'::vector,
                   content_hash = '$hash',
                   kind = ${lit(kind)},
                   importance = $imp,
                   active = TRUE,
                   status = 'active',
                   version = COALESCE(version, 1) + 1,
                   change_reason = ${lit(reason)},
                   access_count = access_count + 1,
                   last_accessed = now(),
                   updated_at = now()
             WHERE id = $id AND active AND ${visibleCondition(workspaceId, conversationId)}
            RETURNING id || E'\t' || 'updated';
        """.trimIndent()
    }

    /**
     * 合并多条记忆到 [canonicalId]：主记忆内容更新并记录合并来源，其余标记为 merged 且指向主记忆编号。
     * 调用方需保证 ids 都属于当前上下文且同作用域；这里仍带可见性过滤作为兜底。
     */
    fun merge(
        canonicalId: Long,
        ids: List<Long>,
        text: String,
        kind: String,
        importance: Double,
        reason: String,
        workspaceId: String,
        conversationId: String,
    ): String {
        val vec = MemoryVector.literal(text)
        val hash = MemoryRanking.contentHash(text)
        val imp = String.format(Locale.US, "%.3f", importance.coerceIn(0.1, 1.0))
        val others = ids.filter { it != canonicalId }.distinct()
        val fromText = ids.distinct().filter { it != canonicalId }.joinToString(",")
        val visible = visibleCondition(workspaceId, conversationId)
        val mergedSql = if (others.isEmpty()) {
            "SELECT 0::bigint AS id"
        } else {
            "UPDATE wizard_memories SET active = FALSE, status = 'merged', superseded_by = $canonicalId, " +
                "change_reason = ${lit(reason)}, updated_at = now() " +
                "WHERE id IN (${others.joinToString(",")}) AND id <> $canonicalId AND active AND $visible RETURNING id"
        }
        return """
            WITH updated AS (
              UPDATE wizard_memories
                 SET content = ${lit(text)},
                     embedding = '$vec'::vector,
                     content_hash = '$hash',
                     kind = ${lit(kind)},
                     importance = $imp,
                     merged_from = CASE WHEN COALESCE(merged_from, '') = '' THEN ${lit(fromText)}
                                        ELSE merged_from || ',' || ${lit(fromText)} END,
                     version = COALESCE(version, 1) + 1,
                     change_reason = ${lit(reason)},
                     access_count = access_count + 1,
                     last_accessed = now(),
                     updated_at = now()
               WHERE id = $canonicalId AND active AND $visible
              RETURNING id
            ),
            merged AS ($mergedSql)
            SELECT $canonicalId || E'\t' || 'merged' || E'\t' || (SELECT count(*) FROM merged)
             WHERE EXISTS (SELECT 1 FROM updated);
        """.trimIndent()
    }

    /**
     * 用新结论取代旧记忆：主编号 [canonicalId] 保持 active 并写入新内容，
     * [oldIds] 中其余旧记忆标记为 superseded 且 superseded_by = canonicalId。
     */
    fun supersede(
        canonicalId: Long,
        oldIds: List<Long>,
        text: String,
        kind: String,
        importance: Double,
        reason: String,
        workspaceId: String,
        conversationId: String,
    ): String {
        val vec = MemoryVector.literal(text)
        val hash = MemoryRanking.contentHash(text)
        val imp = String.format(Locale.US, "%.3f", importance.coerceIn(0.1, 1.0))
        val others = oldIds.filter { it != canonicalId }.distinct()
        val visible = visibleCondition(workspaceId, conversationId)
        val supersededSql = if (others.isEmpty()) {
            "SELECT 0::bigint AS id"
        } else {
            "UPDATE wizard_memories SET active = FALSE, status = 'superseded', superseded_by = $canonicalId, " +
                "change_reason = ${lit(reason)}, updated_at = now() " +
                "WHERE id IN (${others.joinToString(",")}) AND id <> $canonicalId AND active AND $visible RETURNING id"
        }
        return """
            WITH updated AS (
              UPDATE wizard_memories
                 SET content = ${lit(text)},
                     embedding = '$vec'::vector,
                     content_hash = '$hash',
                     kind = ${lit(kind)},
                     importance = $imp,
                     active = TRUE,
                     status = 'active',
                     version = COALESCE(version, 1) + 1,
                     change_reason = ${lit(reason)},
                     access_count = access_count + 1,
                     last_accessed = now(),
                     updated_at = now()
               WHERE id = $canonicalId AND active AND $visible
              RETURNING id
            ),
            superseded AS ($supersededSql)
            SELECT $canonicalId || E'\t' || 'superseded' || E'\t' || (SELECT count(*) FROM superseded)
             WHERE EXISTS (SELECT 1 FROM updated);
        """.trimIndent()
    }

    /** 归档记忆：不物理删除，保留历史但不再参与检索与召回 */
    fun archive(id: Long, reason: String, workspaceId: String, conversationId: String): String =
        "UPDATE wizard_memories SET active = FALSE, status = 'archived', change_reason = ${lit(reason)}, " +
            "updated_at = now() WHERE id = $id AND active AND ${visibleCondition(workspaceId, conversationId)} RETURNING id;"

    /** 恢复被归档/取代/合并的记忆为 active（不会自动恢复其他被合并项） */
    fun restore(id: Long, reason: String, workspaceId: String, conversationId: String): String =
        "UPDATE wizard_memories SET active = TRUE, status = 'active', superseded_by = 0, " +
            "change_reason = ${lit(reason)}, updated_at = now() WHERE id = $id AND ${visibleCondition(workspaceId, conversationId)} RETURNING id;"

    /** 当前上下文里可自动整理合并的 active 记忆（工作区级 + 当前对话级，不含全局） */
    fun activeForOrganize(workspaceId: String, conversationId: String, limit: Int = MemoryOrganizer.MAX_CANDIDATES): String {
        val ws = lit(workspaceId)
        val convPart = if (conversationId.isBlank()) {
            ""
        } else {
            " OR (scope = 'conversation' AND scope_key = ${lit(conversationId)} AND parent_workspace_id = $ws)"
        }
        return "SELECT id, scope, scope_key, COALESCE(parent_workspace_id, ''), kind, " +
            "round(importance::numeric, 2), ${cleanContent("content")} FROM wizard_memories " +
            "WHERE active AND ((scope = 'workspace' AND scope_key = $ws)$convPart) ORDER BY id LIMIT ${limit.coerceIn(2, 500)};"
    }

    private fun pool(
        scope: MemoryScope,
        vectorLiteral: String,
        kindFilter: String,
        limit: Int,
        scopeWhere: String,
    ): String {
        val kindSql = if (kindFilter.isEmpty()) "" else " AND kind = ${lit(kindFilter)}"
        return """
            (SELECT '${scope.wire}', id, round((1 - (embedding <=> '$vectorLiteral'::vector))::numeric, 4), kind,
                    round(importance::numeric, 2),
                    round((extract(epoch from created_at) * 1000)::numeric)::bigint,
                    round((extract(epoch from last_accessed) * 1000)::numeric)::bigint,
                    access_count, ${cleanContent("content")},
                    COALESCE(status, 'active'), COALESCE(superseded_by, 0), COALESCE(merged_from, ''),
                    COALESCE(version, 1)
               FROM wizard_memories
              WHERE active AND scope = '${scope.wire}' AND $scopeWhere$kindSql
              ORDER BY embedding <=> '$vectorLiteral'::vector
              LIMIT $limit)
        """.trimIndent()
    }

    /** 三腿分池检索：对话池、工作区池、全局池各自限额，硬过滤跨工作区/跨对话记忆 */
    fun search(
        vectorLiteral: String,
        kindFilter: String,
        workspaceId: String,
        conversationId: String,
    ): String {
        val wsLit = lit(workspaceId)
        val pools = mutableListOf<String>()
        if (conversationId.isNotBlank()) {
            pools += pool(
                scope = MemoryScope.CONVERSATION,
                vectorLiteral = vectorLiteral,
                kindFilter = kindFilter,
                limit = MemoryTierPolicy.candidateLimit(MemoryScope.CONVERSATION),
                scopeWhere = "scope_key = ${lit(conversationId)} AND parent_workspace_id = $wsLit",
            )
        }
        pools += pool(
            scope = MemoryScope.WORKSPACE,
            vectorLiteral = vectorLiteral,
            kindFilter = kindFilter,
            limit = MemoryTierPolicy.candidateLimit(MemoryScope.WORKSPACE),
            scopeWhere = "scope_key = $wsLit",
        )
        pools += pool(
            scope = MemoryScope.GLOBAL,
            vectorLiteral = vectorLiteral,
            kindFilter = kindFilter,
            limit = MemoryTierPolicy.candidateLimit(MemoryScope.GLOBAL),
            scopeWhere = "scope_key = ${lit(MemoryScope.GLOBAL_KEY)}",
        )
        return pools.joinToString("\nUNION ALL\n") + ";"
    }

    /** 当前上下文可见的最近记忆：当前对话级、当前工作区级与全局级 */
    fun recent(workspaceId: String, conversationId: String, count: Int): String {
        val wsLit = lit(workspaceId)
        val convPart = if (conversationId.isBlank()) {
            ""
        } else {
            " OR (scope = 'conversation' AND scope_key = ${lit(conversationId)} AND parent_workspace_id = $wsLit)"
        }
        return "SELECT scope, id, round(extract(epoch from created_at))::bigint, kind, round(importance::numeric, 2), " +
            "${cleanContent("content")} FROM wizard_memories " +
            "WHERE active AND ((scope = 'workspace' AND scope_key = $wsLit)$convPart OR scope = 'global') " +
            "ORDER BY id DESC LIMIT $count;"
    }

    /** 删除单条记忆：只能删当前工作区/当前对话/全局，不能触碰其他工作区 */
    fun delete(id: Long, workspaceId: String, conversationId: String): String {
        val wsLit = lit(workspaceId)
        val convPart = if (conversationId.isBlank()) {
            ""
        } else {
            " OR (scope = 'conversation' AND scope_key = ${lit(conversationId)} AND parent_workspace_id = $wsLit)"
        }
        return "DELETE FROM wizard_memories WHERE id = $id AND " +
            "(scope = 'global' OR (scope = 'workspace' AND scope_key = $wsLit)$convPart) RETURNING id;"
    }

    /** 状态统计：各级有效条数、当前上下文可见条数与待审批全局提升数 */
    fun status(workspaceId: String, conversationId: String): String {
        val wsLit = lit(workspaceId)
        val convLit = lit(conversationId)
        return "SELECT " +
            "(SELECT count(*) FROM wizard_memories WHERE active AND scope = 'conversation' AND scope_key = $convLit AND parent_workspace_id = $wsLit), " +
            "(SELECT count(*) FROM wizard_memories WHERE active AND scope = 'workspace' AND scope_key = $wsLit), " +
            "(SELECT count(*) FROM wizard_memories WHERE active AND scope = 'global'), " +
            "(SELECT count(*) FROM wizard_memory_promotions WHERE status = 'pending' AND target_scope = 'global'), " +
            "(SELECT count(*) FROM wizard_memories WHERE active AND ((scope = 'workspace' AND scope_key = $wsLit)" +
            (if (conversationId.isBlank()) "" else " OR (scope = 'conversation' AND scope_key = $convLit AND parent_workspace_id = $wsLit)") +
            " OR scope = 'global'));"
    }

    /** 待审批的全局提升候选列表（含操作类型与目标记忆编号） */
    fun pendingPromotions(count: Int): String =
        "SELECT id, kind, round(importance::numeric, 2), round(extract(epoch from created_at))::bigint, " +
            "COALESCE(operation, 'add'), COALESCE(target_memory_id, 0), COALESCE(merged_ids, ''), " +
            "COALESCE(change_reason, ''), ${cleanContent("content")} FROM wizard_memory_promotions " +
            "WHERE status = 'pending' AND target_scope = 'global' ORDER BY id DESC LIMIT $count;"

    /** 全局级草稿/更新/合并/取代进入待审批队列，同一内容已有待审批项时不重复入队 */
    fun queuePromotion(
        content: String,
        kind: String,
        importance: Double,
        conversationId: String,
        promotedFrom: String,
        operation: String = "add",
        targetMemoryId: Long = 0L,
        mergedIds: String = "",
        reason: String = "",
    ): String {
        val litText = lit(content)
        val kindLit = lit(kind)
        val imp = String.format(Locale.US, "%.3f", importance.coerceIn(0.1, 1.0))
        val hash = MemoryRanking.contentHash(content)
        val convLit = lit(conversationId)
        val fromLit = lit(promotedFrom.ifBlank { if (conversationId.isNotBlank()) "conversation:$conversationId" else "" })
        val opLit = lit(operation)
        val targetExpr = targetMemoryId.coerceAtLeast(0L).toString()
        val mergedLit = lit(mergedIds)
        val reasonLit = lit(reason)
        return """
            WITH ins AS (
              INSERT INTO wizard_memory_promotions(
                content, kind, importance, content_hash, target_scope, source_conversation_id, promoted_from,
                operation, target_memory_id, merged_ids, change_reason
              )
              SELECT $litText, $kindLit, $imp, '$hash', 'global', $convLit, $fromLit,
                     $opLit, $targetExpr, $mergedLit, $reasonLit
               WHERE NOT EXISTS (
                 SELECT 1 FROM wizard_memory_promotions
                  WHERE status = 'pending' AND target_scope = 'global' AND content_hash = '$hash'
                    AND COALESCE(operation, 'add') = $opLit AND COALESCE(target_memory_id, 0) = $targetExpr
               )
              RETURNING id
            )
            SELECT 'queued' AS info FROM ins
            UNION ALL
            SELECT 'pending_duplicate' WHERE NOT EXISTS (SELECT 1 FROM ins);
        """.trimIndent()
    }

    /** 读取一条待审批提升的完整内容与操作信息 */
    fun promotionRow(id: Long): String =
        "SELECT id, kind, round(importance::numeric, 2), content_hash, promoted_from, " +
            "COALESCE(operation, 'add'), COALESCE(target_memory_id, 0), COALESCE(merged_ids, ''), " +
            "COALESCE(change_reason, ''), ${cleanContent("content")} FROM wizard_memory_promotions " +
            "WHERE id = $id AND status = 'pending' AND target_scope = 'global' LIMIT 1;"

    /** 更新待审批提升的处理结果：approved / local / rejected */
    fun updatePromotionStatus(id: Long, status: String): String =
        "UPDATE wizard_memory_promotions SET status = ${lit(status)}, decided_at = now() " +
            "WHERE id = $id AND status = 'pending' RETURNING id;"

    /** 删除工作区：清理工作区级 + 其下所有对话级，不触碰全局记忆 */
    fun purgeWorkspace(workspaceId: String): String {
        val wsLit = lit(workspaceId)
        return "DELETE FROM wizard_memories WHERE " +
            "(scope = 'workspace' AND scope_key = $wsLit) " +
            "OR (scope = 'conversation' AND parent_workspace_id = $wsLit) " +
            "OR (workspace_id = $wsLit AND scope = 'workspace');"
    }

    /** 删除对话：只清除该对话的对话级记忆，不触碰工作区级与全局级 */
    fun purgeConversation(conversationId: String, workspaceId: String): String {
        val convLit = lit(conversationId)
        val wsLit = lit(workspaceId)
        return "DELETE FROM wizard_memories WHERE scope = 'conversation' " +
            "AND scope_key = $convLit AND parent_workspace_id = $wsLit;"
    }

    /** 读取当前对话的对话级记忆，供删除前提炼提升 */
    fun conversationMemories(conversationId: String, workspaceId: String, limit: Int = 40): String {
        val convLit = lit(conversationId)
        val wsLit = lit(workspaceId)
        return "SELECT id, kind, round(importance::numeric, 2), ${cleanContent("content")} " +
            "FROM wizard_memories WHERE active AND scope = 'conversation' " +
            "AND scope_key = $convLit AND parent_workspace_id = $wsLit ORDER BY id DESC LIMIT $limit;"
    }
}
