#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""记忆子系统预置工具共享实现（MemoryVector / MemorySql / MemoryRanking /
MemoryTierPolicy / MemoryScope / MemorySchemaReport 与容器 PostgreSQL 执行链路的
Python 3 标准库移植）。

四个记忆预置包各自携带一份完全相同的本模块，保证单独安装、校验和升级时不依赖
其他工具包。核心行为、SQL、排序、文案与宿主 Kotlin 实现逐项对齐。
"""

import hashlib
import math
import os
import re
import struct
import subprocess
import time
from dataclasses import dataclass, field
from typing import List, Optional

# ---------------------------------------------------------------------------
# MemoryVector
# ---------------------------------------------------------------------------


def _f32(value):
    """把 Python float 舍入成 Kotlin/Java Float（IEEE-754 binary32）。"""
    return struct.unpack("f", struct.pack("f", float(value)))[0]


DIMENSIONS = 256


def _is_ascii_letter_or_digit(ch):
    return ("a" <= ch <= "z") or ("A" <= ch <= "Z") or ("0" <= ch <= "9")


def _is_cjk(ch):
    return 0x4E00 <= ord(ch) <= 0x9FFF


class MemoryVector:
    DIMENSIONS = DIMENSIONS

    @staticmethod
    def embed(text):
        vector = [0.0] * DIMENSIONS
        normalized = (text or "").lower().strip()
        if not normalized:
            return vector
        tokens = []
        word = []
        for ch in normalized:
            if _is_ascii_letter_or_digit(ch):
                word.append(ch)
            elif word:
                tokens.append("".join(word))
                word = []
            if _is_cjk(ch):
                tokens.append(ch)
        if word:
            tokens.append("".join(word))
        for i in range(0, max(0, len(normalized) - 1)):
            pair = normalized[i:i + 2]
            if any(_is_cjk(ch) for ch in pair) or all(ch.isalnum() for ch in pair):
                tokens.append(pair)
        for token in tokens:
            MemoryVector._add_token(vector, "w:" + token, _f32(1.0))
        for i in range(0, max(0, len(normalized) - 2)):
            tri = normalized[i:i + 3]
            if not any(ch.isspace() for ch in tri):
                MemoryVector._add_token(vector, "c:" + tri, _f32(0.35))
        total = 0.0
        for value in vector:
            total += float(value) * value
        length = _f32(math.sqrt(total))
        if length > 0.0:
            for i in range(len(vector)):
                vector[i] = _f32(vector[i] / length)
        return vector

    @staticmethod
    def literal(text):
        return MemoryVector.literal_of(MemoryVector.embed(text))

    @staticmethod
    def literal_of(vector):
        return "[" + ",".join(format(value, ".6f") for value in vector) + "]"

    @staticmethod
    def _add_token(vector, token, weight):
        digest = hashlib.sha256(token.encode("utf-8")).digest()
        first = (digest[0] << 8) | digest[1]
        sign = 1.0 if (digest[2] & 1) == 0 else -1.0
        product = _f32(sign * weight)
        index = first % DIMENSIONS
        vector[index] = _f32(vector[index] + product)


# ---------------------------------------------------------------------------
# MemoryScope / MemoryTierPolicy / MemoryRanking
# ---------------------------------------------------------------------------


class MemoryScope:
    GLOBAL = "global"
    WORKSPACE = "workspace"
    CONVERSATION = "conversation"
    GLOBAL_KEY = "global"
    LABELS = {GLOBAL: "全局", WORKSPACE: "工作区", CONVERSATION: "对话"}

    @classmethod
    def parse_or_null(cls, raw):
        cleaned = (raw or "").strip().lower()
        if cleaned in ("global", "全局", "container", "容器", "account", "账号"):
            return cls.GLOBAL
        if cleaned in ("workspace", "工作区", "project", "项目", "default", "默认"):
            return cls.WORKSPACE
        if cleaned in ("conversation", "对话", "session", "会话", "chat", "task"):
            return cls.CONVERSATION
        return None

    @classmethod
    def normalize(cls, raw, fallback=WORKSPACE):
        parsed = cls.parse_or_null(raw)
        return parsed if parsed is not None else fallback

    @classmethod
    def label(cls, scope):
        return cls.LABELS.get(scope, cls.LABELS[cls.WORKSPACE])

    @classmethod
    def display_label(cls, scope):
        return "全局（背景约束）" if scope == cls.GLOBAL else cls.label(scope)


class MemoryTierPolicy:
    CONVERSATION_QUOTA = 3
    WORKSPACE_QUOTA = 3
    GLOBAL_QUOTA = 2
    CONVERSATION_MIN_SCORE = 0.26
    WORKSPACE_MIN_SCORE = 0.34
    GLOBAL_MIN_SCORE = 0.58
    GLOBAL_MIN_VECTOR = 0.66
    GLOBAL_MIN_LEXICAL = 0.50
    CROSS_SCOPE_DUPLICATE_SIMILARITY = 0.88
    SCOPE_ORDER = (MemoryScope.CONVERSATION, MemoryScope.WORKSPACE, MemoryScope.GLOBAL)

    @staticmethod
    def quota(scope):
        if scope == MemoryScope.CONVERSATION:
            return MemoryTierPolicy.CONVERSATION_QUOTA
        if scope == MemoryScope.WORKSPACE:
            return MemoryTierPolicy.WORKSPACE_QUOTA
        return MemoryTierPolicy.GLOBAL_QUOTA

    @staticmethod
    def min_score(scope):
        if scope == MemoryScope.CONVERSATION:
            return MemoryTierPolicy.CONVERSATION_MIN_SCORE
        if scope == MemoryScope.WORKSPACE:
            return MemoryTierPolicy.WORKSPACE_MIN_SCORE
        return MemoryTierPolicy.GLOBAL_MIN_SCORE

    @staticmethod
    def priority(scope):
        if scope == MemoryScope.CONVERSATION:
            return 3
        if scope == MemoryScope.WORKSPACE:
            return 2
        return 1

    @staticmethod
    def candidate_limit(scope):
        if scope == MemoryScope.CONVERSATION:
            return 15
        if scope == MemoryScope.WORKSPACE:
            return 15
        return 8

    @staticmethod
    def global_strong_match(hit):
        return (
            hit.record.vector_score >= MemoryTierPolicy.GLOBAL_MIN_VECTOR
            or hit.lexical_score >= MemoryTierPolicy.GLOBAL_MIN_LEXICAL
            or hit.anchor_score > 0.0
        )

    @staticmethod
    def scope_key(scope, workspace_id, conversation_id):
        if scope == MemoryScope.GLOBAL:
            return MemoryScope.GLOBAL_KEY
        if scope == MemoryScope.WORKSPACE:
            return workspace_id
        return conversation_id

    @staticmethod
    def parent_workspace_id(scope, workspace_id):
        return workspace_id if scope == MemoryScope.CONVERSATION else ""

    @staticmethod
    def storage_workspace_id(scope, workspace_id):
        return MemoryScope.GLOBAL_KEY if scope == MemoryScope.GLOBAL else workspace_id

    @staticmethod
    def accepts(record, scope, workspace_id, conversation_id):
        key = record.scope_key
        parent = record.parent_workspace_id
        if scope == MemoryScope.GLOBAL:
            return not key or key == MemoryScope.GLOBAL_KEY
        if scope == MemoryScope.WORKSPACE:
            return (not key or key == workspace_id) and not parent
        return (
            bool(conversation_id)
            and key == conversation_id
            and (not parent or parent == workspace_id)
        )


@dataclass
class MemoryRecord:
    id: int
    content: str
    vector_score: float
    kind: str = "fact"
    importance: float = 0.5
    created_at_millis: int = 0
    access_count: int = 0
    last_accessed_millis: int = 0
    scope: str = MemoryScope.WORKSPACE
    scope_key: str = ""
    parent_workspace_id: str = ""
    promoted_from: str = ""


@dataclass
class MemoryRankedHit:
    record: MemoryRecord
    final_score: float
    lexical_score: float
    anchor_score: float
    recency_factor: float


@dataclass
class ScopedMemoryHit:
    record: MemoryRecord
    scope: str
    final_score: float
    lexical_score: float
    anchor_score: float
    recency_factor: float
    matched_keywords: List[str] = field(default_factory=list)


@dataclass
class MemoryRetrieval:
    hits: List[ScopedMemoryHit]
    trace: str


class MemoryRanking:
    ALLOWED_KINDS = ("preference", "fact", "task", "conclusion", "general")
    _ALLOWED_SET = set(ALLOWED_KINDS)
    KIND_ALIASES = {
        "preference": ("偏好", "喜好", "习惯"),
        "task": ("任务", "待办", "目标"),
        "conclusion": ("结论", "决定", "方案"),
        "general": ("其他", "其它"),
        "fact": ("事实", "info", "information"),
    }
    _PREFERENCE_CUES = ("喜欢", "偏好", "希望", "要求", "不要", "必须", "记住", "以后", "每次", "习惯", "prefer")
    _TASK_CUES = ("待办", "下一步", "接下来", "未完成", "稍后", "继续", "还需要", "TODO", "待确认")
    _CONCLUSION_CUES = ("已完成", "完成了", "结论", "总结", "成功", "结果", "决定", "方案")
    _IMPORTANT_CUES = ("注意", "关键", "核心", "必须", "记住", "禁止", "重要")
    _TEMPORAL_CUES = (
        "之前", "以前", "过去", "当时", "上次", "上一次", "曾经", "昨天", "去年", "历史", "原来", "旧",
        "last", "previous", "earlier", "ago", "yesterday", "history",
    )
    _ENGLISH_STOP_WORDS = {
        "the", "and", "to", "of", "is", "a", "in", "for", "on", "with", "that", "this", "it", "be", "are",
        "as", "at", "by", "or", "an", "from", "we", "you", "i", "me", "my", "can", "will", "not", "do", "does",
    }
    _ANCHOR_RE = re.compile(
        r"""https?://[^\s，。；"'<>）]+"""
        r"""|(?:~|\.{1,2})?/[A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)+"""
        r"""|[A-Za-z]:\\[^\s，。；]+"""
        r"""|`[^`\n]{2,80}`"""
        r"""|\bv?\d+\.\d+(?:\.\d+){0,2}\b"""
        r"""|\b[A-Za-z][A-Za-z0-9]*(?:_[A-Za-z0-9]+)+\b"""
        r"""|\b[0-9a-f]{7,40}\b"""
        r"""|\b[\w-]+\.(?:kt|java|py|md|json|xml|apk|sh|conf)\b""",
        re.ASCII,
    )
    _TERM_RE = re.compile(r"[a-z0-9_]{2,}", re.ASCII)
    _SPACE_RE = re.compile(r"\s+", re.ASCII)

    @staticmethod
    def is_allowed_kind(raw):
        cleaned = (raw or "").strip().lower()
        if not cleaned:
            return True
        if cleaned in MemoryRanking._ALLOWED_SET:
            return True
        return any(cleaned in values for values in MemoryRanking.KIND_ALIASES.values())

    @staticmethod
    def normalize_content(text):
        return MemoryRanking._SPACE_RE.sub(" ", (text or "").replace("\u0000", "").strip())

    @staticmethod
    def content_hash(text):
        normalized = MemoryRanking.normalize_content(text).lower()
        return hashlib.sha256(normalized.encode("utf-8")).hexdigest()

    @staticmethod
    def normalize_kind(kind, content=""):
        cleaned = (kind or "").strip().lower()
        mapping = {
            "preference": "preference", "偏好": "preference", "喜好": "preference", "习惯": "preference",
            "task": "task", "任务": "task", "待办": "task", "目标": "task",
            "conclusion": "conclusion", "结论": "conclusion", "决定": "conclusion", "方案": "conclusion",
            "general": "general", "其他": "general", "其它": "general",
            "fact": "fact", "事实": "fact", "info": "fact", "information": "fact",
        }
        mapped = mapping.get(cleaned, cleaned)
        if mapped in MemoryRanking._ALLOWED_SET:
            return mapped
        if cleaned:
            return "fact"
        lower = (content or "").lower()
        if any(cue in lower for cue in MemoryRanking._PREFERENCE_CUES):
            return "preference"
        if any(cue in lower for cue in MemoryRanking._TASK_CUES):
            return "task"
        if any(cue in lower for cue in MemoryRanking._CONCLUSION_CUES):
            return "conclusion"
        return "fact"

    @staticmethod
    def normalize_kind_filter(kind):
        cleaned = (kind or "").strip().lower()
        if not cleaned or cleaned in ("all", "any"):
            return ""
        return cleaned if cleaned in MemoryRanking._ALLOWED_SET else ""

    @staticmethod
    def infer_importance(content, kind):
        lower = (content or "").lower()
        if kind == "preference":
            base = 0.78
        elif kind == "conclusion":
            base = 0.66
        elif kind == "task":
            base = 0.64
        elif kind == "general":
            base = 0.45
        else:
            base = 0.5
        bonus = 0.1 if any(cue in lower for cue in MemoryRanking._IMPORTANT_CUES) else 0.0
        return min(1.0, max(0.1, base + bonus))

    @staticmethod
    def is_temporal_query(query):
        lower = (query or "").lower()
        return any(cue in lower for cue in MemoryRanking._TEMPORAL_CUES)

    @staticmethod
    def term_set(text):
        lower = (text or "").lower()
        terms = []
        seen = set()

        def add(term):
            if term not in seen:
                seen.add(term)
                terms.append(term)

        cjk_run = []

        def flush_cjk():
            if not cjk_run:
                return
            run = "".join(cjk_run)
            if len(run) == 1:
                add(run)
            else:
                for i in range(len(run) - 1):
                    add(run[i:i + 2])
            cjk_run.clear()

        for ch in lower:
            if _is_cjk(ch):
                cjk_run.append(ch)
            else:
                flush_cjk()
        flush_cjk()
        for match in MemoryRanking._TERM_RE.finditer(lower):
            word = match.group(0)
            all_digits = all("0" <= ch <= "9" for ch in word)
            if len(word) >= 2 and word not in MemoryRanking._ENGLISH_STOP_WORDS and not (all_digits and len(word) > 4):
                add(word)
        return terms

    @staticmethod
    def extract_anchors(text):
        anchors = set()
        for match in MemoryRanking._ANCHOR_RE.finditer(text or ""):
            value = match.group(0).strip().strip("`").rstrip("，。；)）]]")
            if len(value) >= 3:
                anchors.add(value.lower())
        return anchors

    @staticmethod
    def lexical_score(query, content):
        query_terms = MemoryRanking.term_set(query)
        if not query_terms:
            return 0.0
        content_lower = (content or "").lower()
        matched = sum(1 for term in query_terms if term in content_lower)
        return min(1.0, max(0.0, matched / len(query_terms)))

    @staticmethod
    def anchor_score(query, content):
        query_anchors = MemoryRanking.extract_anchors(query)
        if not query_anchors:
            return 0.0
        content_anchors = MemoryRanking.extract_anchors(content)
        content_lower = (content or "").lower()
        matched = sum(1 for anchor in query_anchors if anchor in content_anchors or anchor in content_lower)
        return min(1.0, max(0.0, matched / len(query_anchors)))

    @staticmethod
    def recency_factor(created_at_millis, now_millis, temporal_query):
        if temporal_query:
            return 1.0
        if created_at_millis <= 0 or now_millis <= created_at_millis:
            return 1.5
        age_days = (now_millis - created_at_millis) / 86400000.0
        return min(1.5, max(0.3, 0.3 + 1.2 * (0.5 ** (age_days / 30.0))))

    @staticmethod
    def _score_hit(query, record, now_millis, temporal):
        vector = min(1.0, max(0.0, record.vector_score))
        lexical = MemoryRanking.lexical_score(query, record.content)
        anchor = MemoryRanking.anchor_score(query, record.content)
        recency = MemoryRanking.recency_factor(record.created_at_millis, now_millis, temporal)
        importance_boost = 0.95 + 0.1 * min(1.0, max(0.0, record.importance))
        reinforcement = 1.0 + min(0.05, math.log(1.0 + max(0, record.access_count)) * 0.01)
        fused = (vector * 0.60 + lexical * 0.22 + anchor * 0.18) * recency * importance_boost * reinforcement
        return MemoryRankedHit(
            record=record,
            final_score=min(fused, 1.5),
            lexical_score=lexical,
            anchor_score=anchor,
            recency_factor=recency,
        )

    @staticmethod
    def rank(query, candidates, limit, now_millis=None, min_score=0.0):
        if not candidates or limit <= 0:
            return []
        if now_millis is None:
            now_millis = int(time.time() * 1000)
        temporal = MemoryRanking.is_temporal_query(query)
        floor = min(1.0, max(0.0, min_score))
        hits = [MemoryRanking._score_hit(query, record, now_millis, temporal) for record in candidates]
        hits = [hit for hit in hits if hit.final_score >= floor]
        hits.sort(key=lambda hit: (-hit.final_score, -hit.record.vector_score, -hit.record.created_at_millis))
        return hits[:limit]

    @staticmethod
    def retrieve(query, candidates, workspace_id, conversation_id, limit=8, now_millis=None, min_score=0.0):
        if not candidates or limit <= 0:
            return MemoryRetrieval([], "检索留痕：无候选")
        if now_millis is None:
            now_millis = int(time.time() * 1000)
        temporal = MemoryRanking.is_temporal_query(query)
        floor = min(1.0, max(0.0, min_score))
        query_terms = MemoryRanking.term_set(query)
        query_anchors = MemoryRanking.extract_anchors(query)
        scope_pools = {scope: [] for scope in MemoryTierPolicy.SCOPE_ORDER}
        dropped_low = 0
        dropped_anchor = 0
        dropped_scope = 0

        for record in candidates:
            scope = MemoryScope.parse_or_null(record.scope) or MemoryScope.WORKSPACE
            if not MemoryTierPolicy.accepts(record, scope, workspace_id, conversation_id):
                dropped_scope += 1
                continue
            base = MemoryRanking._score_hit(query, record, now_millis, temporal)
            required = max(floor, MemoryTierPolicy.min_score(scope))
            if base.final_score < required:
                dropped_low += 1
                continue
            if query_anchors and base.anchor_score <= 0.0:
                dropped_anchor += 1
                continue
            if scope == MemoryScope.GLOBAL and not MemoryTierPolicy.global_strong_match(base):
                dropped_low += 1
                continue
            content_lower = (record.content or "").lower()
            keywords = [term for term in query_terms if term in content_lower][:6]
            scope_pools[scope].append(
                ScopedMemoryHit(
                    record=record,
                    scope=scope,
                    final_score=base.final_score,
                    lexical_score=base.lexical_score,
                    anchor_score=base.anchor_score,
                    recency_factor=base.recency_factor,
                    matched_keywords=keywords,
                )
            )

        def comparator(hit):
            return (
                -hit.final_score,
                -hit.record.vector_score,
                -hit.lexical_score,
                -hit.record.importance,
                -max(hit.record.last_accessed_millis, hit.record.created_at_millis),
            )

        dropped_duplicate = 0
        kept = []
        for scope in MemoryTierPolicy.SCOPE_ORDER:
            pool = sorted(scope_pools[scope], key=comparator)[:MemoryTierPolicy.quota(scope)]
            more_specific = [hit for hit in kept if hit.scope != scope]
            for hit in pool:
                if any(MemoryRanking.is_duplicate_content(other.record.content, hit.record.content) for other in more_specific):
                    dropped_duplicate += 1
                    continue
                kept.append(hit)
        final_hits = sorted(
            kept,
            key=lambda hit: (
                -MemoryTierPolicy.priority(hit.scope),
                -hit.final_score,
                -hit.record.vector_score,
            ),
        )[:limit]

        if not final_hits:
            hit_summary = "无"
        else:
            parts = []
            for hit in final_hits:
                score = "%.3f" % hit.final_score
                keywords = ",".join(hit.matched_keywords)
                parts.append(
                    "%s#%s=%s" % (MemoryScope.label(hit.scope), hit.record.id, score)
                    + ("(%s)" % keywords if keywords else "")
                )
            hit_summary = "；".join(parts)
        quota_summary = "、".join(
            "%s %d/%d" % (
                MemoryScope.label(scope),
                min(len(scope_pools[scope]), MemoryTierPolicy.quota(scope)),
                MemoryTierPolicy.quota(scope),
            )
            for scope in MemoryTierPolicy.SCOPE_ORDER
        )
        trace = (
            "检索留痕：命中 %s；配额 %s；丢弃 低分%d/标识未命中%d/跨级重复%d/越界%d"
            % (hit_summary, quota_summary, dropped_low, dropped_anchor, dropped_duplicate, dropped_scope)
        )
        return MemoryRetrieval(final_hits, trace)

    @staticmethod
    def is_duplicate_content(a, b):
        left = MemoryRanking.normalize_content(a)
        right = MemoryRanking.normalize_content(b)
        if not left or not right:
            return False
        if MemoryRanking.content_hash(left) == MemoryRanking.content_hash(right):
            return True
        va = MemoryVector.embed(left)
        vb = MemoryVector.embed(right)
        dot = 0.0
        for i in range(len(va)):
            dot += float(va[i]) * vb[i]
        return dot >= MemoryTierPolicy.CROSS_SCOPE_DUPLICATE_SIMILARITY


# ---------------------------------------------------------------------------
# MemorySql
# ---------------------------------------------------------------------------


def _lit(value):
    text = "" if value is None else str(value)
    return "'" + text.replace("'", "''") + "'"


def _clean_content(col="content"):
    return "replace(replace(replace(%s, E'\\t', ' '), chr(10), ' '), chr(13), ' ')" % col


def _fmt3(value):
    return "%.3f" % min(1.0, max(0.1, float(value)))


class MemorySql:
    MEMORY_TABLES = ("wizard_memories", "wizard_memory_promotions")

    @staticmethod
    def schema_columns():
        tables = ", ".join(_lit(table) for table in MemorySql.MEMORY_TABLES)
        return (
            "SELECT c.table_name, c.column_name, c.data_type, c.is_nullable, "
            "COALESCE(c.column_default, ''), c.udt_name "
            "FROM information_schema.columns c "
            "WHERE c.table_name IN (%s) "
            "ORDER BY c.table_name, c.ordinal_position;" % tables
        )

    @staticmethod
    def schema_indexes():
        tables = ", ".join(_lit(table) for table in MemorySql.MEMORY_TABLES)
        return (
            "SELECT i.tablename, i.indexname, i.indexdef FROM pg_indexes i "
            "WHERE i.tablename IN (%s) ORDER BY i.tablename, i.indexname;" % tables
        )

    @staticmethod
    def schema_extensions():
        return "SELECT e.extname, e.extversion FROM pg_extension e ORDER BY e.extname;"

    @staticmethod
    def schema_vector_columns():
        tables = ", ".join(_lit(table) for table in MemorySql.MEMORY_TABLES)
        return (
            "SELECT t.relname, a.attname, a.atttypmod FROM pg_attribute a "
            "JOIN pg_class t ON t.oid = a.attrelid "
            "WHERE t.relname IN (%s) AND NOT a.attisdropped "
            "AND a.atttypid = 'vector'::regtype ORDER BY t.relname, a.attname;" % tables
        )

    @staticmethod
    def store(
        text,
        kind,
        importance,
        workspace_id,
        scope,
        scope_key,
        parent_workspace_id="",
        promoted_from="",
    ):
        lit_text = _lit(text)
        key_lit = _lit(scope_key)
        parent_lit = _lit(parent_workspace_id)
        promoted_lit = _lit(promoted_from)
        workspace_lit = _lit(workspace_id)
        vec = MemoryVector.literal(text)
        content_hash = MemoryRanking.content_hash(text)
        imp = _fmt3(importance)
        scope_lit = _lit(scope)
        kind_lit = _lit(kind)
        return """WITH candidate AS (
  SELECT id, sim FROM (
    (SELECT id, (1 - (embedding <=> '%s'::vector))::float8 AS sim
       FROM wizard_memories
      WHERE active AND scope = %s AND scope_key = %s
      ORDER BY embedding <=> '%s'::vector LIMIT 3)
    UNION
    (SELECT id, 1.0::float8 AS sim FROM wizard_memories
      WHERE active AND scope = %s AND scope_key = %s AND content_hash = '%s' LIMIT 1)
  ) c LIMIT 4
),
updated AS (
  UPDATE wizard_memories m
     SET content = CASE WHEN char_length(%s) > char_length(m.content) THEN %s ELSE m.content END,
         embedding = CASE WHEN char_length(%s) > char_length(m.content) THEN '%s'::vector ELSE m.embedding END,
         content_hash = CASE WHEN char_length(%s) > char_length(m.content) THEN '%s' ELSE m.content_hash END,
         kind = CASE WHEN char_length(%s) > char_length(m.content) THEN %s ELSE m.kind END,
         importance = LEAST(1.0, GREATEST(m.importance, %s) + 0.05),
         promoted_from = CASE WHEN %s <> '' THEN %s ELSE m.promoted_from END,
         access_count = m.access_count + 1,
         last_accessed = now(),
         updated_at = now()
    FROM candidate c
   WHERE m.id = c.id AND (m.content_hash = '%s' OR c.sim >= 0.94)
RETURNING m.id
),
inserted AS (
  INSERT INTO wizard_memories(
    content, embedding, kind, importance, content_hash, workspace_id,
    scope, scope_key, parent_workspace_id, promoted_from
  )
  SELECT %s, '%s'::vector, %s, %s, '%s', %s,
         %s, %s, NULLIF(%s, ''), %s
   WHERE NOT EXISTS (SELECT 1 FROM updated)
RETURNING id
)
SELECT id || E'\\t' || 'merged' AS info FROM updated
UNION ALL
SELECT id || E'\\t' || 'inserted' AS info FROM inserted""" % (
            vec, scope_lit, key_lit, vec,
            scope_lit, key_lit, content_hash,
            lit_text, lit_text,
            lit_text, vec,
            lit_text, content_hash,
            lit_text, kind_lit,
            imp,
            promoted_lit, promoted_lit,
            content_hash,
            lit_text, vec, kind_lit, imp, content_hash, workspace_lit,
            scope_lit, key_lit, parent_lit, promoted_lit,
        )

    @staticmethod
    def _pool(scope, vector_literal, kind_filter, limit, scope_where):
        kind_sql = "" if not kind_filter else " AND kind = %s" % _lit(kind_filter)
        return """(SELECT '%s', id, round((1 - (embedding <=> '%s'::vector))::numeric, 4), kind,
        round(importance::numeric, 2),
        round((extract(epoch from created_at) * 1000)::numeric)::bigint,
        round((extract(epoch from last_accessed) * 1000)::numeric)::bigint,
        access_count, %s
   FROM wizard_memories
  WHERE active AND scope = '%s' AND %s%s
  ORDER BY embedding <=> '%s'::vector
  LIMIT %d)""" % (
            scope, vector_literal, _clean_content(), scope, scope_where, kind_sql, vector_literal, limit
        )

    @staticmethod
    def search(vector_literal, kind_filter, workspace_id, conversation_id):
        ws_lit = _lit(workspace_id)
        pools = []
        if conversation_id.strip():
            pools.append(
                MemorySql._pool(
                    MemoryScope.CONVERSATION,
                    vector_literal,
                    kind_filter,
                    MemoryTierPolicy.candidate_limit(MemoryScope.CONVERSATION),
                    "scope_key = %s AND parent_workspace_id = %s" % (_lit(conversation_id), ws_lit),
                )
            )
        pools.append(
            MemorySql._pool(
                MemoryScope.WORKSPACE,
                vector_literal,
                kind_filter,
                MemoryTierPolicy.candidate_limit(MemoryScope.WORKSPACE),
                "scope_key = %s" % ws_lit,
            )
        )
        pools.append(
            MemorySql._pool(
                MemoryScope.GLOBAL,
                vector_literal,
                kind_filter,
                MemoryTierPolicy.candidate_limit(MemoryScope.GLOBAL),
                "scope_key = %s" % _lit(MemoryScope.GLOBAL_KEY),
            )
        )
        return "\nUNION ALL\n".join(pools) + ";"

    @staticmethod
    def recent(workspace_id, conversation_id, count):
        ws_lit = _lit(workspace_id)
        if not conversation_id.strip():
            conv_part = ""
        else:
            conv_part = " OR (scope = 'conversation' AND scope_key = %s AND parent_workspace_id = %s)" % (
                _lit(conversation_id), ws_lit
            )
        return (
            "SELECT scope, id, round(extract(epoch from created_at))::bigint, kind, round(importance::numeric, 2), "
            + _clean_content()
            + " FROM wizard_memories "
            + "WHERE active AND ((scope = 'workspace' AND scope_key = " + ws_lit + ")" + conv_part + " OR scope = 'global') "
            + "ORDER BY id DESC LIMIT " + str(count) + ";"
        )

    @staticmethod
    def delete(record_id, workspace_id, conversation_id):
        ws_lit = _lit(workspace_id)
        if not conversation_id.strip():
            conv_part = ""
        else:
            conv_part = " OR (scope = 'conversation' AND scope_key = %s AND parent_workspace_id = %s)" % (
                _lit(conversation_id), ws_lit
            )
        return (
            "DELETE FROM wizard_memories WHERE id = %d AND " % int(record_id)
            + "(scope = 'global' OR (scope = 'workspace' AND scope_key = " + ws_lit + ")" + conv_part + ") RETURNING id;"
        )

    @staticmethod
    def status(workspace_id, conversation_id):
        ws_lit = _lit(workspace_id)
        conv_lit = _lit(conversation_id)
        conv_part = "" if not conversation_id.strip() else (
            " OR (scope = 'conversation' AND scope_key = %s AND parent_workspace_id = %s)" % (conv_lit, ws_lit)
        )
        return (
            "SELECT "
            + "(SELECT count(*) FROM wizard_memories WHERE active AND scope = 'conversation' AND scope_key = "
            + conv_lit + " AND parent_workspace_id = " + ws_lit + "), "
            + "(SELECT count(*) FROM wizard_memories WHERE active AND scope = 'workspace' AND scope_key = " + ws_lit + "), "
            + "(SELECT count(*) FROM wizard_memories WHERE active AND scope = 'global'), "
            + "(SELECT count(*) FROM wizard_memory_promotions WHERE status = 'pending' AND target_scope = 'global'), "
            + "(SELECT count(*) FROM wizard_memories WHERE active AND ((scope = 'workspace' AND scope_key = " + ws_lit + ")"
            + conv_part
            + " OR scope = 'global'));"
        )

    @staticmethod
    def pending_promotions(count):
        return (
            "SELECT id, kind, round(importance::numeric, 2), round(extract(epoch from created_at))::bigint, "
            + _clean_content()
            + " FROM wizard_memory_promotions "
            + "WHERE status = 'pending' AND target_scope = 'global' ORDER BY id DESC LIMIT " + str(count) + ";"
        )

    @staticmethod
    def queue_promotion(content, kind, importance, conversation_id, promoted_from):
        lit_text = _lit(content)
        kind_lit = _lit(kind)
        imp = _fmt3(importance)
        content_hash = MemoryRanking.content_hash(content)
        conv_lit = _lit(conversation_id)
        if not promoted_from.strip():
            default_from = ("conversation:%s" % conversation_id) if conversation_id.strip() else ""
        else:
            default_from = promoted_from
        from_lit = _lit(default_from)
        return """WITH ins AS (
  INSERT INTO wizard_memory_promotions(
    content, kind, importance, content_hash, target_scope, source_conversation_id, promoted_from
  )
  SELECT %s, %s, %s, '%s', 'global', %s, %s
   WHERE NOT EXISTS (
     SELECT 1 FROM wizard_memory_promotions
      WHERE status = 'pending' AND target_scope = 'global' AND content_hash = '%s'
   )
  RETURNING id
)
SELECT 'queued' AS info FROM ins
UNION ALL
SELECT 'pending_duplicate' WHERE NOT EXISTS (SELECT 1 FROM ins);""" % (
            lit_text, kind_lit, imp, content_hash, conv_lit, from_lit, content_hash
        )

    @staticmethod
    def promotion_row(record_id):
        return (
            "SELECT id, kind, round(importance::numeric, 2), content_hash, promoted_from, "
            + _clean_content()
            + " FROM wizard_memory_promotions "
            + "WHERE id = %d AND status = 'pending' AND target_scope = 'global' LIMIT 1;" % int(record_id)
        )

    @staticmethod
    def update_promotion_status(record_id, status):
        return (
            "UPDATE wizard_memory_promotions SET status = %s, decided_at = now() "
            "WHERE id = %d AND status = 'pending' RETURNING id;" % (_lit(status), int(record_id))
        )

    @staticmethod
    def purge_workspace(workspace_id):
        ws_lit = _lit(workspace_id)
        return (
            "DELETE FROM wizard_memories WHERE "
            + "(scope = 'workspace' AND scope_key = " + ws_lit + ") "
            + "OR (scope = 'conversation' AND parent_workspace_id = " + ws_lit + ") "
            + "OR (workspace_id = " + ws_lit + " AND scope = 'workspace');"
        )

    @staticmethod
    def purge_conversation(conversation_id, workspace_id):
        return (
            "DELETE FROM wizard_memories WHERE scope = 'conversation' "
            "AND scope_key = %s AND parent_workspace_id = %s;" % (_lit(conversation_id), _lit(workspace_id))
        )

    @staticmethod
    def conversation_memories(conversation_id, workspace_id, limit=40):
        return (
            "SELECT id, kind, round(importance::numeric, 2), " + _clean_content()
            + " FROM wizard_memories WHERE active AND scope = 'conversation' "
            + "AND scope_key = %s AND parent_workspace_id = %s ORDER BY id DESC LIMIT %d;"
            % (_lit(conversation_id), _lit(workspace_id), int(limit))
        )


# ---------------------------------------------------------------------------
# MemorySchemaReport
# ---------------------------------------------------------------------------


@dataclass
class MemorySchemaColumn:
    table: str
    name: str
    type: str
    nullable: bool
    default_value: str
    udt: str


@dataclass
class MemorySchemaIndex:
    table: str
    name: str
    definition: str


@dataclass
class MemorySchemaExtension:
    name: str
    version: str


@dataclass
class MemorySchemaVector:
    table: str
    column: str
    typmod: int


def _parse_int_or_none(text):
    if text is None or not re.fullmatch(r"[+-]?\d+", text):
        return None
    try:
        value = int(text)
    except ValueError:
        return None
    if value < -2147483648 or value > 2147483647:
        return None
    return value


class MemorySchemaReport:
    @staticmethod
    def parse_column(line):
        parts = line.split("\t", 5)
        if len(parts) < 6:
            return None
        return MemorySchemaColumn(
            table=parts[0],
            name=parts[1],
            type=parts[2],
            nullable=parts[3].lower() == "yes",
            default_value=parts[4],
            udt=parts[5],
        )

    @staticmethod
    def parse_index(line):
        parts = line.split("\t", 2)
        if len(parts) < 3:
            return None
        return MemorySchemaIndex(table=parts[0], name=parts[1], definition=parts[2])

    @staticmethod
    def parse_extension(line):
        parts = line.split("\t", 1)
        if len(parts) < 2:
            return None
        return MemorySchemaExtension(name=parts[0], version=parts[1])

    @staticmethod
    def parse_vector(line):
        parts = line.split("\t", 2)
        if len(parts) < 3:
            return None
        typmod = _parse_int_or_none(parts[2])
        if typmod is None:
            return None
        return MemorySchemaVector(table=parts[0], column=parts[1], typmod=typmod)

    @staticmethod
    def vector_dimension(typmod):
        # pgvector 的 atttypmod 直接等于维度（vector(256) -> 256），无维度约束时为 -1
        return typmod if typmod > 0 else None

    @staticmethod
    def _display_type(col):
        return col.udt if (col.udt.strip() and col.udt != col.type) else col.type

    @staticmethod
    def format(columns, indexes, extensions, vectors):
        out = []
        out.append("记忆库表结构（只读，来自 PostgreSQL 系统目录）：\n")
        tables = []
        for col in columns:
            if col.table not in tables:
                tables.append(col.table)
        if not tables:
            tables = list(MemorySql.MEMORY_TABLES)
        for table in tables:
            out.append("\n【表 %s】\n" % table)
            table_columns = [col for col in columns if col.table == table]
            if not table_columns:
                out.append("（未读取到列定义）\n")
            else:
                for col in table_columns:
                    out.append("- %s：%s" % (col.name, MemorySchemaReport._display_type(col)))
                    out.append("，%s" % ("可空" if col.nullable else "非空"))
                    if col.default_value.strip():
                        out.append("，默认 %s" % col.default_value)
                    out.append("\n")
            table_indexes = [idx for idx in indexes if idx.table == table]
            if table_indexes:
                out.append("  索引：\n")
                for idx in table_indexes:
                    out.append("  - %s：%s\n" % (idx.name, idx.definition))
            table_vectors = [vec for vec in vectors if vec.table == table]
            for vec in table_vectors:
                dim = MemorySchemaReport.vector_dimension(vec.typmod)
                out.append("  向量列 %s：" % vec.column)
                if dim is not None:
                    out.append("维度 %d" % dim)
                else:
                    out.append("维度未知")
                out.append("\n")
        out.append("\n已安装扩展：\n")
        if not extensions:
            out.append("（未读取到扩展列表）\n")
        else:
            for ext in extensions:
                out.append("- %s 版本 %s\n" % (ext.name, ext.version))
        return "".join(out).rstrip()


# ---------------------------------------------------------------------------
# Container PostgreSQL execution
# ---------------------------------------------------------------------------

DEFAULT_PGDATA = "/var/lib/wizard/pgdata"
DEFAULT_PGPORT = "54329"
DEFAULT_DATABASE = "wizard_memory"
DEFAULT_DB_USER = "postgres"
DEFAULT_SOCKET_DIR = "/tmp"
DEFAULT_PG_CTL = "/usr/bin/pg_ctl"
DEFAULT_PSQL = "/usr/bin/psql"
DEFAULT_PG_LOG = "/var/lib/wizard/postgres.log"
DEFAULT_SHM_LIB = "/usr/lib/libwizard_shm.so"
CLEANUP_TIMEOUT_SEC = 30.0
OUTPUT_LIMIT = 8000


@dataclass
class PgConfig:
    pgdata: str = DEFAULT_PGDATA
    socket_dir: str = DEFAULT_SOCKET_DIR
    pgport: str = DEFAULT_PGPORT
    db_user: str = DEFAULT_DB_USER
    database: str = DEFAULT_DATABASE
    pg_ctl: str = DEFAULT_PG_CTL
    psql: str = DEFAULT_PSQL
    pg_log: str = DEFAULT_PG_LOG
    shm_lib: str = DEFAULT_SHM_LIB


def pg_config():
    """读取容器内 PostgreSQL 参数；默认值与 ContainerProvision 完全一致。

    支持环境变量覆盖（PGDATA / SOCKET_DIR / PGPORT / DB_USER / DATABASE 及
    WMB_* 前缀），便于 wmb-tool 宿环境或测试隔离；容器真实环境未设置时使用常量。
    """
    return PgConfig(
        pgdata=os.environ.get("WMB_PGDATA") or os.environ.get("PGDATA") or DEFAULT_PGDATA,
        socket_dir=os.environ.get("WMB_SOCKET_DIR") or os.environ.get("SOCKET_DIR") or DEFAULT_SOCKET_DIR,
        pgport=os.environ.get("WMB_PGPORT") or os.environ.get("PGPORT") or DEFAULT_PGPORT,
        db_user=os.environ.get("WMB_DB_USER") or os.environ.get("DB_USER") or DEFAULT_DB_USER,
        database=os.environ.get("WMB_DATABASE") or os.environ.get("DATABASE") or DEFAULT_DATABASE,
        pg_ctl=os.environ.get("WMB_PG_CTL") or os.environ.get("PG_CTL") or DEFAULT_PG_CTL,
        psql=os.environ.get("WMB_PSQL") or DEFAULT_PSQL,
        pg_log=os.environ.get("WMB_PG_LOG") or DEFAULT_PG_LOG,
        shm_lib=os.environ.get("WMB_SHM_LIB") or DEFAULT_SHM_LIB,
    )


def _child_env(config, with_shm, with_pgoptions):
    env = dict(os.environ)
    env["PGDATA"] = config.pgdata
    env["SOCKET_DIR"] = config.socket_dir
    env["PGPORT"] = config.pgport
    env["DB_USER"] = config.db_user
    env["DATABASE"] = config.database
    if with_shm and os.path.isfile(config.shm_lib):
        existing = env.get("LD_PRELOAD", "")
        env["LD_PRELOAD"] = config.shm_lib + (":" + existing if existing else "")
    if with_pgoptions:
        env["PGOPTIONS"] = "-c hnsw.ef_search=80"
    return env


def _decode(data):
    if data is None:
        return ""
    if isinstance(data, str):
        return data
    return data.decode("utf-8", errors="replace")


def _run_process(args, env, timeout_sec, input_bytes=None, stdout=subprocess.PIPE, stderr=subprocess.PIPE):
    if timeout_sec <= 0:
        return 124, "", "命令执行超时"
    try:
        proc = subprocess.run(
            args,
            input=input_bytes,
            stdout=stdout,
            stderr=stderr,
            env=env,
            timeout=timeout_sec,
            check=False,
        )
    except subprocess.TimeoutExpired:
        return 124, "", "命令执行超时"
    except OSError as exc:
        return 127, "", str(exc)
    return proc.returncode, _decode(proc.stdout), _decode(proc.stderr)


def _remaining(deadline):
    return max(0.0, deadline - time.monotonic())


def run_query(sql, tuple_only=True, timeout_ms=60000, config=None):
    """复刻 ContainerProvision.queryScript：状态检查/停库—启库—psql—finally 停库。

    SQL 经 stdin 传给 `psql -f -`，避免长记忆文本进入命令行参数。
    执行失败、异常或超时都会在 finally 中尝试 `pg_ctl -m fast -w stop`。
    """
    cfg = config or pg_config()
    deadline = time.monotonic() + max(0.001, float(timeout_ms) / 1000.0)
    base_env = _child_env(cfg, with_shm=True, with_pgoptions=False)

    # 与 queryScript 一致：已在运行先 fast stop，再 start；start 失败直接返回（trap 尚未注册）
    status_code, _, _ = _run_process(
        [cfg.pg_ctl, "-D", cfg.pgdata, "status"],
        base_env,
        _remaining(deadline),
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    if status_code == 0:
        _run_process(
            [cfg.pg_ctl, "-D", cfg.pgdata, "-m", "fast", "-w", "stop"],
            base_env,
            _remaining(deadline),
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )

    start_code, _, start_err = _run_process(
        [cfg.pg_ctl, "-D", cfg.pgdata, "-l", cfg.pg_log, "-w", "start"],
        base_env,
        _remaining(deadline),
        stdout=subprocess.DEVNULL,
        stderr=subprocess.PIPE,
    )
    if start_code != 0:
        return start_code, start_err

    env = _child_env(cfg, with_shm=True, with_pgoptions=True)
    flags = ["-qAt", "-F", "\t"] if tuple_only else ["-q", "-P", "pager=off"]
    args = [
        cfg.psql,
        "-h", cfg.socket_dir,
        "-p", cfg.pgport,
        "-U", cfg.db_user,
        "-d", cfg.database,
        "-v", "ON_ERROR_STOP=1",
    ] + flags + ["-f", "-"]
    try:
        remaining = _remaining(deadline)
        code, out, err = _run_process(
            args,
            env,
            remaining,
            input_bytes=(sql or "").encode("utf-8"),
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
        )
        if code == 124:
            return 124, "记忆库操作超时"
        return code, out
    finally:
        _run_process(
            [cfg.pg_ctl, "-D", cfg.pgdata, "-m", "fast", "-w", "stop"],
            base_env,
            CLEANUP_TIMEOUT_SEC,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )


def execute_sql(sql, timeout_ms=60000, config=None):
    """返回 (exitCode, lines)：成功时每行去首尾空白并过滤空行；失败时单元素为 trim 后输出。"""
    code, output = run_query(sql, tuple_only=True, timeout_ms=timeout_ms, config=config)
    if code != 0:
        return code, [(output or "").strip()]
    rows = []
    for line in (output or "").splitlines():
        text = line.strip()
        if text:
            rows.append(text)
    return 0, rows


# ---------------------------------------------------------------------------
# 宿主 memoryTool / memorySchemaTool 动作面移植
# ---------------------------------------------------------------------------


def _opt_int(args, key, default):
    value = args.get(key, default)
    if value is None:
        return default
    if isinstance(value, bool):
        return default
    if isinstance(value, int):
        return value
    if isinstance(value, float):
        return int(value)
    if isinstance(value, str):
        try:
            float_value = float(value.strip())
            if math.isnan(float_value):
                return default
            return int(float_value)
        except (ValueError, OverflowError):
            return default
    return default


def _opt_float(args, key, default):
    value = args.get(key, default)
    if value is None or isinstance(value, bool):
        return default
    try:
        result = float(value)
    except (TypeError, ValueError):
        return default
    return default if math.isnan(result) else result


def _opt_string(args, key):
    value = args.get(key)
    if value is None:
        return ""
    if isinstance(value, str):
        return value
    if isinstance(value, bool):
        return "true" if value else "false"
    return str(value)


def _parse_long_or_none(raw):
    text = _opt_string(raw).strip() if not isinstance(raw, str) else raw.strip()
    if not re.fullmatch(r"[+-]?\d+", text):
        return None
    try:
        value = int(text)
    except ValueError:
        return None
    if value < -9223372036854775808 or value > 9223372036854775807:
        return None
    return value


def _parse_double_or_none(text):
    if text is None:
        return None
    value = str(text).strip()
    if not value:
        return None
    lowered = value.lower()
    if lowered in ("nan", "+nan", "-nan"):
        return float("nan")
    if lowered in ("infinity", "+infinity", "inf"):
        return float("inf")
    if lowered in ("-infinity", "-inf"):
        return float("-inf")
    try:
        return float(value)
    except ValueError:
        return None


def current_workspace_id():
    raw = os.environ.get("WMB_WORKSPACE_ID")
    if raw is None or not raw.strip():
        return "default"
    return raw


def current_task_id():
    raw = os.environ.get("WMB_TASK_ID")
    if raw is None or not raw.strip():
        return "default"
    return raw


def _fail(prefix, code, lines):
    detail = ""
    if lines and lines[0] and lines[0].strip():
        detail = lines[0][:1200]
    if not detail:
        detail = "退出码 %d" % code
    return prefix + detail, True


def memory_tool(
    action,
    content="",
    query="",
    record_id=-1,
    limit=5,
    kind="",
    min_score=0.0,
    scope="",
    exec_sql=None,
    config=None,
):
    """完整移植宿主 memoryTool 的全部动作面，返回 (output, is_error)。"""
    exec_fn = exec_sql or execute_sql
    verb = (action or "").strip().lower()
    count = min(20, max(1, int(limit)))
    workspace_id = current_workspace_id()
    task_id = current_task_id()
    conversation_id = "" if task_id == "default" else task_id
    cfg = config or pg_config()

    def exec_kotlin(sql_text, timeout_ms=60000):
        return exec_fn(sql_text, timeout_ms)

    if verb == "store":
        text = MemoryRanking.normalize_content(content)
        if not text:
            return "memory_save 需要提供 content（要记住的内容）", True
        if len(text) > 4000:
            return "记忆内容过长（%d 字），请压缩到 4000 字以内。" % len(text), True
        scope_raw = (scope or "").strip()
        if not scope_raw:
            requested = MemoryScope.WORKSPACE
        else:
            requested = MemoryScope.parse_or_null(scope_raw)
            if requested is None:
                return (
                    "scope 取值非法：%s。合法作用域为 global（全局）、workspace（工作区）、conversation（对话）。" % scope_raw,
                    True,
                )
        if requested == MemoryScope.CONVERSATION and not conversation_id:
            return "当前没有对话上下文，不能写入对话级记忆；请改用 workspace 或 global（全局需审批）。", True
        kind_raw = (kind or "").strip()
        if kind_raw and not MemoryRanking.is_allowed_kind(kind_raw):
            return "kind 取值非法：%s。合法类型为 preference、fact、task、conclusion、general。" % kind_raw, True
        stored_kind = MemoryRanking.normalize_kind(kind, text)
        stored_importance = MemoryRanking.infer_importance(text, stored_kind)
        scope_key = MemoryTierPolicy.scope_key(requested, workspace_id, conversation_id)
        parent = MemoryTierPolicy.parent_workspace_id(requested, workspace_id)
        storage_workspace = MemoryTierPolicy.storage_workspace_id(requested, workspace_id)
        sql_text = MemorySql.store(
            text=text,
            kind=stored_kind,
            importance=stored_importance,
            workspace_id=storage_workspace,
            scope=requested,
            scope_key=scope_key,
            parent_workspace_id=parent,
        )
        code, rows = exec_kotlin(sql_text)
        if code != 0:
            return _fail("记忆库操作失败：", code, rows)
        if not rows:
            return "写入成功，但没有返回记忆编号", False
        row = rows[-1]
        parts = row.split("\t", 1)
        new_id = parts[0]
        merged = len(parts) > 1 and parts[1] == "merged"
        label = MemoryScope.display_label(requested)
        if merged:
            action_text = "已与已有%s记忆 #%s 合并强化" % (label, new_id)
        else:
            action_text = "已存入%s记忆 #%s" % (label, new_id)
        hint = "（已经用户批准）" if requested == MemoryScope.GLOBAL else ""
        return (
            "%s%s（类型 %s，重要度 %.2f，PostgreSQL 向量库已保存）"
            % (action_text, hint, stored_kind, stored_importance),
            False,
        )

    if verb == "search":
        text = (query or "").strip()
        if not text:
            return "memory_search(action=search) 需要提供 query（要检索的问题或关键词）", True
        kind_filter = MemoryRanking.normalize_kind_filter(kind)
        vec = MemoryVector.literal(text)
        sql_text = MemorySql.search(vec, kind_filter, workspace_id, conversation_id)
        code, rows = exec_kotlin(sql_text, 90000)
        if code != 0:
            return _fail("记忆检索失败：", code, rows)
        records = []
        for line in rows:
            parts = line.split("\t", 8)
            if len(parts) < 9:
                continue
            record_id_value = _parse_long_or_none(parts[1])
            if record_id_value is None:
                continue
            scope_wire = MemoryScope.parse_or_null(parts[0]) or MemoryScope.WORKSPACE
            vector_score = _parse_double_or_none(parts[2])
            if vector_score is None or math.isnan(vector_score):
                vector_score = 0.0
            importance = _parse_double_or_none(parts[4])
            if importance is None or math.isnan(importance):
                importance = 0.5
            created = _parse_long_or_none(parts[5])
            access = _parse_long_or_none(parts[7])
            last_access = _parse_long_or_none(parts[6])
            if scope_wire == MemoryScope.GLOBAL:
                scope_key = MemoryScope.GLOBAL_KEY
            elif scope_wire == MemoryScope.WORKSPACE:
                scope_key = workspace_id
            else:
                scope_key = conversation_id
            records.append(
                MemoryRecord(
                    id=record_id_value,
                    content=parts[8],
                    vector_score=vector_score,
                    kind=parts[3] if parts[3].strip() else "fact",
                    importance=importance,
                    created_at_millis=created if created is not None else 0,
                    access_count=access if access is not None else 0,
                    last_accessed_millis=last_access if last_access is not None else 0,
                    scope=scope_wire,
                    scope_key=scope_key,
                    parent_workspace_id=workspace_id if scope_wire == MemoryScope.CONVERSATION else "",
                )
            )
        now_millis = int(time.time() * 1000)
        floor = min(1.0, max(0.0, float(min_score)))
        retrieval = MemoryRanking.retrieve(
            query=text,
            candidates=records,
            workspace_id=workspace_id,
            conversation_id=conversation_id,
            limit=count,
            now_millis=now_millis,
            min_score=floor,
        )
        if not retrieval.hits:
            return "没有找到相关记忆；可以降低 min_score 或换个关键词。\n" + retrieval.trace, False
        lines = []
        for hit in retrieval.hits:
            lines.append(
                "• [%s · #%d · 综合 %.3f · 向量 %.3f · %s] %s"
                % (
                    MemoryScope.display_label(hit.scope),
                    hit.record.id,
                    hit.final_score,
                    hit.record.vector_score,
                    hit.record.kind,
                    hit.record.content,
                )
            )
        body = "\n".join(lines)
        output = (
            "找到 %d 条相关记忆（按作用域配额与相关度排序）：\n%s\n%s"
            % (len(retrieval.hits), body, retrieval.trace)
        )
        return output[:OUTPUT_LIMIT], False

    if verb == "recent":
        sql_text = MemorySql.recent(workspace_id, conversation_id, count)
        code, rows = exec_kotlin(sql_text)
        if code != 0:
            return _fail("记忆查询失败：", code, rows)
        if not rows:
            return "记忆库还是空的，可以先调用 memory_save 保存内容。", False
        now_sec = int(time.time() * 1000) // 1000
        lines = []
        for line in rows:
            parts = line.split("\t", 5)
            if len(parts) >= 6:
                scope_label = MemoryScope.label(MemoryScope.normalize(parts[0]))
                created = _parse_long_or_none(parts[2])
                if created is None:
                    created = now_sec
                minutes = max(0, now_sec - created) // 60
                lines.append("[%s · #%s · %s · %d 分钟前] %s" % (scope_label, parts[1], parts[3], minutes, parts[5]))
            else:
                lines.append(line)
        text = "\n".join(lines)
        return ("最近 %d 条记忆：\n" % len(rows)) + text[:OUTPUT_LIMIT], False

    if verb == "delete":
        if record_id <= 0:
            return "memory_review(action=delete) 需要提供有效的记忆编号 id", True
        sql_text = MemorySql.delete(record_id, workspace_id, conversation_id)
        code, rows = exec_kotlin(sql_text)
        if code != 0:
            return _fail("删除记忆失败：", code, rows)
        if not rows:
            return "没有找到编号为 %d 的记忆，或它不属于当前工作区。" % record_id, True
        return "已删除记忆 #%d" % record_id, False

    if verb == "status":
        sql_text = MemorySql.status(workspace_id, conversation_id)
        code, rows = exec_kotlin(sql_text)
        if code != 0:
            return _fail("读取记忆状态失败：", code, rows)
        parts = rows[-1].split("\t") if rows else []
        def part_long(index, default=0):
            if index < len(parts):
                value = _parse_long_or_none(parts[index])
                if value is not None:
                    return value
            return default
        conv_count = part_long(0, 0)
        ws_count = part_long(1, 0)
        global_count = part_long(2, 0)
        pending_count = part_long(3, 0)
        visible_count = part_long(4, conv_count + ws_count + global_count)
        connect_line = (
            "容器内连接：psql -h %s -p %s -U %s -d %s"
            "（仅本机 Unix socket 可用，外部不可连；本机受信任连接，未配置密码，不要在记忆或日志里记录口令）"
            % (cfg.socket_dir, cfg.pgport, cfg.db_user, cfg.database)
        )
        return (
            "容器记忆库已连接：PostgreSQL + pgvector。对话级 %d 条，工作区级 %d 条，"
            "全局级 %d 条；当前上下文可用 %d 条，待审批全局提升 %d 条。\n%s"
            % (conv_count, ws_count, global_count, visible_count, pending_count, connect_line),
            False,
        )

    if verb == "pending":
        code, rows = exec_kotlin(MemorySql.pending_promotions(count))
        if code != 0:
            return _fail("读取待审批提升失败：", code, rows)
        if not rows:
            return "没有待审批的全局记忆提升。", False
        now_sec = int(time.time() * 1000) // 1000
        lines = []
        for line in rows:
            parts = line.split("\t", 4)
            if len(parts) >= 5:
                created = _parse_long_or_none(parts[3])
                if created is None:
                    created = now_sec
                minutes = max(0, now_sec - created) // 60
                lines.append("• [#%s · %s · 重要度 %s · %d 分钟前] %s" % (parts[0], parts[1], parts[2], minutes, parts[4]))
            else:
                lines.append(line)
        joined = "\n".join(lines)
        return (
            "待审批的全局记忆提升（请让用户选择：批准写入全局 / 留在工作区 / 丢弃）：\n"
            + joined
            + "\n处理时调用 memory_review 的 approve、keep_local 或 reject，并带上对应 id。",
            False,
        )

    if verb in ("approve", "keep_local"):
        if record_id <= 0:
            return "memory_review(action=%s) 需要提供待审批提升的编号 id" % verb, True
        read_code, read_rows = exec_kotlin(MemorySql.promotion_row(record_id), 30000)
        if read_code != 0:
            return _fail("读取待审批提升失败：", read_code, read_rows)
        parts = read_rows[-1].split("\t", 5) if read_rows else []
        if len(parts) < 6:
            return "没有找到编号为 %d 的待审批提升，可能已经处理。" % record_id, True
        promoted_kind = parts[1] if parts[1].strip() else "fact"
        promoted_importance = _parse_double_or_none(parts[2])
        if promoted_importance is None or math.isnan(promoted_importance):
            promoted_importance = 0.5
        promoted_from = parts[4]
        promoted_content = parts[5]
        target_scope = MemoryScope.GLOBAL if verb == "approve" else MemoryScope.WORKSPACE
        scope_key = MemoryScope.GLOBAL_KEY if target_scope == MemoryScope.GLOBAL else workspace_id
        storage_workspace = MemoryTierPolicy.storage_workspace_id(target_scope, workspace_id)
        store_text = MemorySql.store(
            text=promoted_content,
            kind=promoted_kind,
            importance=promoted_importance,
            workspace_id=storage_workspace,
            scope=target_scope,
            scope_key=scope_key,
            promoted_from=promoted_from,
        )
        write_code, write_rows = exec_kotlin(store_text)
        if write_code != 0:
            return _fail("写入记忆失败：", write_code, write_rows)
        status = "approved" if verb == "approve" else "local"
        upd_code, upd_rows = exec_kotlin(MemorySql.update_promotion_status(record_id, status), 30000)
        if upd_code != 0:
            return _fail("更新待审批状态失败：", upd_code, upd_rows)
        stored_row = (write_rows[-1] if write_rows else "").split("\t", 1)
        new_id = stored_row[0] if stored_row and stored_row[0].strip() else "?"
        merged = len(stored_row) > 1 and stored_row[1] == "merged"
        label = MemoryScope.display_label(target_scope)
        action_text = "已合并到%s记忆 #%s" % (label, new_id) if merged else "已写入%s记忆 #%s" % (label, new_id)
        return "已处理待审批提升 #%d：%s。" % (record_id, action_text), False

    if verb == "reject":
        if record_id <= 0:
            return "memory_review(action=reject) 需要提供待审批提升的编号 id", True
        code, rows = exec_kotlin(MemorySql.update_promotion_status(record_id, "rejected"), 30000)
        if code != 0:
            return _fail("丢弃待审批提升失败：", code, rows)
        if not rows:
            return "没有找到编号为 %d 的待审批提升，可能已经处理。" % record_id, True
        return "已丢弃待审批提升 #%d。" % record_id, False

    return (
        "不支持的 action：%s，可用 store / search / recent / status / pending / approve / keep_local / reject / delete；"
        "请按用途分别使用 memory_search、memory_save 或 memory_review" % action,
        True,
    )


def memory_schema_report(exec_sql=None, timeout_ms=60000):
    """完整移植宿主 memorySchemaTool：四次只读查询与报告格式化。"""
    exec_fn = exec_sql or execute_sql
    queries = (
        ("读取记忆表结构失败：", MemorySql.schema_columns()),
        ("读取记忆表索引失败：", MemorySql.schema_indexes()),
        ("读取数据库扩展失败：", MemorySql.schema_extensions()),
        ("读取向量列信息失败：", MemorySql.schema_vector_columns()),
    )
    results = []
    for prefix, sql_text in queries:
        code, rows = exec_fn(sql_text, timeout_ms)
        if code != 0:
            detail = ""
            if rows and rows[0] and rows[0].strip():
                detail = rows[0][:1200]
            if not detail:
                detail = "退出码 %d" % code
            return prefix + detail, True
        results.append(rows)
    col_rows, idx_rows, ext_rows, vec_rows = results
    columns = [parsed for parsed in (MemorySchemaReport.parse_column(line) for line in col_rows) if parsed]
    indexes = [parsed for parsed in (MemorySchemaReport.parse_index(line) for line in idx_rows) if parsed]
    extensions = [parsed for parsed in (MemorySchemaReport.parse_extension(line) for line in ext_rows) if parsed]
    vectors = [parsed for parsed in (MemorySchemaReport.parse_vector(line) for line in vec_rows) if parsed]
    if not columns:
        return "查询成功，但没有读取到记忆表的列定义；请确认记忆库已完成初始化。", True
    return MemorySchemaReport.format(columns, indexes, extensions, vectors), False