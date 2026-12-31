#!/usr/bin/env python3
"""Actual SQLite host fixture. Old input is real emitted v6 DDL (RED); GREEN
uses the current production Kotlin DDL and statement batches. In-memory only."""
import json
import sqlite3
import sys
import unittest

if len(sys.argv) != 3:
    raise SystemExit("usage: verify_memory_proposals_sql.py <actual-frozen-v6.json> <actual-candidate-kotlin-probe.json>")
with open(sys.argv.pop(1), encoding="utf-8") as f:
    OLD = json.load(f)
with open(sys.argv.pop(1), encoding="utf-8") as f:
    CANDIDATE = json.load(f)

def db_from(ddl):
    db = sqlite3.connect(":memory:", isolation_level=None)
    db.execute("PRAGMA foreign_keys=ON")
    for sql in ddl: db.execute(sql)
    assert db.execute("PRAGMA foreign_keys").fetchone()[0] == 1
    return db

def one(db, sql, args=()):
    return db.execute(sql,args).fetchone()[0]

def seed(db):
    db.execute("INSERT INTO conversations(id,title,created_at,updated_at,active_leaf_id) VALUES ('c','fixture',1,2,'a')")
    db.execute("INSERT INTO message_nodes(id,conversation_id,role,content,status,created_at,updated_at) VALUES ('u','c','USER','favorite tea','COMPLETED',1,2)")
    db.execute("INSERT INTO message_nodes(id,conversation_id,parent_id,role,content,status,created_at,updated_at) VALUES ('a','c','u','ASSISTANT','','STREAMING',2,3)")

def require_tables(db):
    assert one(db,"SELECT count(*) FROM sqlite_master WHERE type='table' AND name='memory_proposals'")==1, "actual pending proposal table missing"
    return CANDIDATE["steps"]

def step(db, name):
    x = CANDIDATE["steps"][name]
    return db.execute(x["sql"],x["args"])

def run_plan(db, name, fault_at=None):
    db.execute("BEGIN IMMEDIATE")
    try:
        for index,x in enumerate(CANDIDATE["batches"][name]):
            if index==fault_at: raise RuntimeError("synthetic failure before commit")
            cur=db.execute(x["sql"],x["args"])
            if x["expected"] is not None and cur.rowcount != x["expected"]:
                raise RuntimeError("checked CAS conflict")
        db.commit()
    except Exception:
        db.rollback()
        raise

def create_pending(db):
    step(db,"enqueueCreate")

def memory(db):
    db.execute("INSERT INTO memories(id,scope_type,scope_id,category,content,normalized_content,sensitivity,created_at,updated_at,version,status) VALUES ('m','CONVERSATION','c','FACT','old fact','old fact','NORMAL',1,2,1,'ACTIVE')")
    db.execute("INSERT INTO memory_versions(memory_id,version,content,category,status,changed_at) VALUES ('m',1,'old fact','FACT','ACTIVE',2)")

class MemoryProposalSqlContract(unittest.TestCase):
    def fresh(self):
        db=db_from(CANDIDATE["create"]);self.addCleanup(db.close);seed(db);require_tables(db);return db
    def test_additive_v6_to_latest_preserves_history_and_memory(self):
        db=db_from(OLD["create"]);self.addCleanup(db.close);seed(db);memory(db)
        for migration in ("m67","m78"):
            for sql in CANDIDATE[migration]: db.execute(sql)
        self.assertEqual(0,one(db,"SELECT count(*) FROM pending_file_deletions"))
        require_tables(db)
        self.assertEqual("favorite tea",one(db,"SELECT content FROM message_nodes WHERE id='u'"))
        self.assertEqual("old fact",one(db,"SELECT content FROM memories WHERE id='m'"))
        self.assertEqual(1,one(db,"SELECT count(*) FROM memory_versions"))
        self.assertEqual(0,one(db,"SELECT enabled FROM dream_journal_meta"))
        self.assertEqual([],db.execute("PRAGMA foreign_key_check").fetchall())

    def test_exact_source_revision_and_active_path_guard(self):
        db=self.fresh()
        self.assertEqual(1,step(db,"sourceProof").fetchone()[0])
        self.assertEqual(1,step(db,"pathProof").fetchone()[0])
        db.execute("UPDATE message_nodes SET content='changed' WHERE id='u'")
        self.assertEqual(0,step(db,"sourceProof").fetchone()[0])
        db.execute("UPDATE conversations SET active_leaf_id='u' WHERE id='c'")
        self.assertEqual(0,step(db,"pathProof").fetchone()[0])

    def test_pending_is_durable_but_not_retrievable_as_memory(self):
        db=self.fresh();create_pending(db)
        self.assertEqual("PENDING_REVIEW",one(db,"SELECT state FROM memory_proposals WHERE id='p'"))
        self.assertEqual(0,one(db,"SELECT count(*) FROM memories"))
        self.assertEqual(0,one(db,"SELECT count(*) FROM memory_versions"))
        with self.assertRaises(sqlite3.IntegrityError): step(db,"enqueueCreate")

    def test_create_approval_commits_memory_version_source_and_status_once(self):
        db=self.fresh();create_pending(db);run_plan(db,"approveCreate")
        self.assertEqual("APPROVED",one(db,"SELECT state FROM memory_proposals WHERE id='p'"))
        self.assertEqual("",one(db,"SELECT content FROM memory_proposals WHERE id='p'"))
        self.assertEqual("favorite tea",one(db,"SELECT content FROM memories WHERE id='created'"))
        self.assertEqual("SENSITIVE",one(db,"SELECT sensitivity FROM memories WHERE id='created'"))
        self.assertEqual(1,one(db,"SELECT count(*) FROM memory_versions WHERE memory_id='created'"))
        self.assertEqual("u",one(db,"SELECT message_id FROM memory_sources WHERE memory_id='created'"))
        with self.assertRaises((sqlite3.IntegrityError,RuntimeError)): run_plan(db,"approveCreate")
        self.assertEqual(1,one(db,"SELECT count(*) FROM memories"))
        self.assertEqual([],db.execute("PRAGMA foreign_key_check").fetchall())

    def test_update_version_cas_success_and_stale_rollback(self):
        db=self.fresh();memory(db);step(db,"enqueueUpdate")
        run_plan(db,"approveUpdate")
        self.assertEqual("favorite tea",one(db,"SELECT content FROM memories WHERE id='m'"))
        self.assertEqual(2,one(db,"SELECT version FROM memories WHERE id='m'"))
        self.assertEqual(2,one(db,"SELECT count(*) FROM memory_versions WHERE memory_id='m'"))
        self.assertEqual("APPROVED",one(db,"SELECT state FROM memory_proposals WHERE id='pu'"))
        with self.assertRaises(RuntimeError): run_plan(db,"approveUpdate")
        fresh=self.fresh();memory(fresh);step(fresh,"enqueueUpdate")
        fresh.execute("UPDATE memories SET content='changed',version=2 WHERE id='m'")
        with self.assertRaises(RuntimeError): run_plan(fresh,"approveUpdate")
        self.assertEqual("changed",one(fresh,"SELECT content FROM memories WHERE id='m'"))
        self.assertEqual("PENDING_REVIEW",one(fresh,"SELECT state FROM memory_proposals WHERE id='pu'"))

    def test_reject_or_stale_are_terminal_and_wipe_proposal_content(self):
        db=self.fresh();create_pending(db)
        run_plan(db,"reject")
        self.assertEqual("REJECTED",one(db,"SELECT state FROM memory_proposals WHERE id='p'"))
        self.assertEqual("",one(db,"SELECT source_quote FROM memory_proposals WHERE id='p'"))
        self.assertEqual("",one(db,"SELECT consent_stamp FROM memory_proposals WHERE id='p'"))
        with self.assertRaises(RuntimeError): run_plan(db,"approveCreate")
        self.assertEqual(0,one(db,"SELECT count(*) FROM memories"))

    def test_injected_fault_rolls_back_every_approval_write(self):
        for failure in range(4):
            db=self.fresh();create_pending(db)
            with self.assertRaises(RuntimeError):run_plan(db,"approveCreate",failure)
            self.assertEqual("PENDING_REVIEW",one(db,"SELECT state FROM memory_proposals WHERE id='p'"))
            self.assertEqual(0,one(db,"SELECT count(*) FROM memories"))
            self.assertEqual(0,one(db,"SELECT count(*) FROM memory_versions"))
            self.assertEqual(0,one(db,"SELECT count(*) FROM memory_sources"))

    def test_duplicate_and_tombstone_guards_use_actual_sql(self):
        db=self.fresh()
        self.assertEqual(0,step(db,"duplicateMemory").fetchone()[0])
        self.assertEqual(0,step(db,"contentTombstone").fetchone()[0])
        db.execute("INSERT INTO memories(id,scope_type,scope_id,category,content,normalized_content,created_at,updated_at) VALUES ('same','CONVERSATION','c','FACT','favorite tea','favorite tea',1,2)")
        self.assertEqual(1,step(db,"duplicateMemory").fetchone()[0])
        db.execute("INSERT INTO memory_tombstones(memory_id,content_hash,deleted_at) VALUES ('deleted',?,3)",(CANDIDATE["steps"]["contentTombstone"]["args"][0],))
        self.assertEqual(1,step(db,"contentTombstone").fetchone()[0])

    def test_restore_reset_and_conversation_delete_cannot_resurrect_pending(self):
        db=self.fresh();create_pending(db);run_plan(db,"restoreReset")
        self.assertEqual(0,one(db,"SELECT count(*) FROM memory_proposals"))
        self.assertEqual("favorite tea",one(db,"SELECT content FROM message_nodes WHERE id='u'"))
        another=self.fresh();create_pending(another)
        another.execute("DELETE FROM conversations WHERE id='c'")
        self.assertEqual(0,one(another,"SELECT count(*) FROM memory_proposals"))
        self.assertEqual([],another.execute("PRAGMA foreign_key_check").fetchall())

if __name__=="__main__": unittest.main(verbosity=2)
