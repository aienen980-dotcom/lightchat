#!/usr/bin/env python3
"""Host SQLite migration contract using actual Kotlin DDL manifests.

Usage: python verify_dream_journal_sql.py actual_frozen_v4.json actual_candidate.json
Both manifests MUST be emitted by the compiled project Kotlin probe; no hand-
written candidate DDL. The v1 reconstruction removes only the known v2-added
attachment_ids column from the actual old core DDL; migrations are the actual
Kotlin lists. Native Android SQLiteOpenHelper/BackupManager are NOT executed.
Any test-only transaction/CAS SQL is a schema contract, not a repository claim.
"""
import json
import re
import sqlite3
import sys
import unittest
from pathlib import Path

OLD = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
CUR = json.loads(Path(sys.argv[2]).read_text(encoding="utf-8"))
assert OLD["version"] == 4 and OLD["m45"] == []
assert all(k in OLD and k in CUR for k in ("version", "create", "m12", "m23", "m34", "m45"))
print("Host SQLite", sqlite3.sqlite_version, "actual baseline version", OLD["version"], "candidate", CUR["version"], flush=True)
OLD_TABLES = [
    "api_profiles", "models", "conversations", "message_nodes", "attachments",
    "memories", "memory_versions", "memory_sources", "memory_tombstones",
]
NEW_TABLES = ["dream_journal_meta", "dream_source_events", "dream_terminal_batches"]


def db_with(statements):
    db = sqlite3.connect(":memory:", isolation_level=None)
    db.execute("PRAGMA foreign_keys=ON")
    migrate(db, statements)
    return db


def migrate(db, statements):
    db.execute("BEGIN IMMEDIATE")
    try:
        for statement in statements:
            db.execute(statement)
        db.execute("COMMIT")
    except BaseException:
        db.execute("ROLLBACK")
        raise


def tables(db):
    return {row[0] for row in db.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")}


def columns(db, table):
    return [row[1] for row in db.execute("PRAGMA table_info(" + table + ")")]


def snapshot(db, names):
    return {name: (columns(db, name), sorted(db.execute("SELECT * FROM " + name).fetchall(), key=repr))
            for name in names}


def seed_core(db):
    db.execute("""INSERT INTO api_profiles
        (id,name,protocol,base_url,api_key_ciphertext,created_at,updated_at)
        VALUES('p','Synthetic','OPENAI_CHAT_COMPLETIONS','https://example.invalid','fixture-ciphertext',1,2)""")
    db.execute("""INSERT INTO models
        (profile_id,model_id,display_name,context_window,max_output_tokens,source,updated_at)
        VALUES('p','model','Fixture model',4096,512,'MANUAL',2)""")
    db.executemany("""INSERT INTO conversations
        (id,title,created_at,updated_at,active_leaf_id,profile_id,model_id)
        VALUES(?,?,?,?,?,'p','model')""", [
        ("c1","First",1,8,"r1"), ("c2","Second",2,7,"u2"), ("c3","Third",3,6,"u3")
    ])
    db.executemany("""INSERT INTO message_nodes
        (id,conversation_id,parent_id,role,content,status,created_at,updated_at,usage_json)
        VALUES(?,?,?,?,?,?,?,?,?)""", [
        ("u1","c1",None,"USER","Synthetic user one","COMPLETED",4,4,None),
        ("r1","c1","u1","ASSISTANT","Synthetic reply","COMPLETED",5,6,'{"prompt_tokens":12}'),
        ("b1","c1","u1","ASSISTANT","Alternate branch","COMPLETED",5,6,None),
        ("u2","c2",None,"USER","Synthetic user two","COMPLETED",4,4,None),
        ("u3","c3",None,"USER","Synthetic user three","COMPLETED",3,3,None),
    ])


def seed_attachment(db):
    db.execute("""INSERT INTO attachments
        (id,conversation_id,message_id,display_name,mime_type,size_bytes,local_path,created_at)
        VALUES('att','c1','u1','fixture.txt','text/plain',31,'/synthetic/fixture.txt',4)""")
    db.execute("UPDATE message_nodes SET attachment_ids='[\"att\"]' WHERE id='u1'")


def seed_memory(db, pinned):
    params = ("mem","CONVERSATION","c1","FACT","Synthetic memory","synthetic memory",0.9,4,"NORMAL",10,11,1,"ACTIVE")
    cols = "id,scope_type,scope_id,category,content,normalized_content,confidence,importance,sensitivity,created_at,updated_at,version,status"
    if pinned is not None:
        cols += ",pinned"
        params += (pinned,)
    db.execute("INSERT INTO memories (" + cols + ") VALUES(" + ",".join("?" for _ in params) + ")", params)
    db.execute("""INSERT INTO memory_versions(memory_id,version,content,category,status,changed_at,reason)
        VALUES('mem',1,'Synthetic memory','FACT','ACTIVE',11,'fixture revision')""")
    db.execute("INSERT INTO memory_sources(memory_id,conversation_id,message_id) VALUES('mem','c1','u1')")
    db.execute("INSERT INTO memory_tombstones(memory_id,content_hash,deleted_at) VALUES(?,?,?)",
               ("deleted", "a"*64, 12))


def seed_all(db):
    seed_core(db)
    seed_attachment(db)
    seed_memory(db, 1)


def v1_core_statements():
    # Derived from actual frozen version-4 statements, not a recreated
    # candidate schema. The existing migration adds exactly attachment_ids.
    core_tables = {"api_profiles", "models", "conversations", "message_nodes"}
    statements = []
    for sql in OLD["create"]:
        table = re.search(r"CREATE TABLE IF NOT EXISTS\s+(\w+)\s*\(", sql)
        index = re.search(r"\bON\s+(\w+)\s*\(", sql)
        if table and table.group(1) in core_tables:
            if table.group(1) == "message_nodes":
                sql, count = re.subn(r"^[ \t]*attachment_ids TEXT NOT NULL DEFAULT '\[\]',\s*\n", "", sql, flags=re.M)
                assert count == 1, "v2 column reconstruction requires actual old manifest"
            statements.append(sql)
        elif sql.startswith("CREATE INDEX") and index and index.group(1) in core_tables:
            statements.append(sql)
    return statements


def insert_event(db, message="u1", conversation="c1", digest="a"*64, generation=5, origin="DURABLE_COMMIT"):
    return db.execute("""INSERT INTO dream_source_events(message_id,conversation_id,revision_hash,generation,origin)
        VALUES(?,?,?,?,?)""", (message,conversation,digest,generation,origin)).lastrowid


def insert_terminal(db, digest="b"*64, generation=5, seq=1, outcome="COMMITTED"):
    db.execute("""INSERT INTO dream_terminal_batches(fingerprint,generation,last_sequence,outcome)
        VALUES(?,?,?,?)""", (digest,generation,seq,outcome))


def metadata(db):
    return db.execute("""SELECT singleton_id,enabled,generation,historical_backfill_allowed,revision,cursor,active_batch_json
        FROM dream_journal_meta""").fetchall()


class JournalSQLiteContract(unittest.TestCase):
    def require_new_tables(self, db):
        self.assertTrue(set(NEW_TABLES) <= tables(db), "actual SQLite schema missing journal tables")

    def test_01_additive_version_and_unchanged_old_chain(self):
        self.assertIn(CUR["version"], (5,6))
        for key in ("m12", "m23", "m34"):
            self.assertEqual(CUR[key], OLD[key], key + " legacy migration bytes changed")
        self.assertGreater(len(CUR["m45"]), 0)
        self.assertEqual(CUR["create"][:len(OLD["create"])], OLD["create"])
        self.assertEqual(CUR["create"][len(OLD["create"]):], CUR["m45"] + CUR.get("m56", []))

    def test_02_fresh_default_off_and_metadata_only_no_trigger(self):
        db = db_with(CUR["create"])
        self.require_new_tables(db)
        scope_tables = ["dream_scope_consent"] if CUR["version"] == 6 else []
        self.assertEqual(tables(db), set(OLD_TABLES + NEW_TABLES + scope_tables))
        self.assertEqual(metadata(db), [(1,0,0,0,0,0,None)])
        self.assertEqual(columns(db, "dream_source_events"),
            ["sequence","message_id","conversation_id","revision_hash","generation","origin"])
        self.assertEqual(columns(db, "dream_terminal_batches"),
            ["fingerprint","generation","last_sequence","outcome"])
        seed_core(db)
        self.assertEqual(db.execute("SELECT COUNT(*) FROM dream_source_events").fetchone()[0], 0)
        self.assertEqual(db.execute("SELECT COUNT(*) FROM dream_terminal_batches").fetchone()[0], 0)
        self.assertEqual(db.execute("SELECT name FROM sqlite_master WHERE type='trigger'").fetchall(), [])
        self.assertEqual(db.execute("PRAGMA foreign_key_check").fetchall(), [])
        db.close()

    def test_03_actual_v4_migration_preserves_all_old_rows_and_columns(self):
        db = db_with(OLD["create"])
        seed_all(db)
        before = snapshot(db, OLD_TABLES)
        migrate(db, CUR["m45"])
        self.assertEqual(snapshot(db, OLD_TABLES), before)
        self.require_new_tables(db)
        self.assertEqual(metadata(db), [(1,0,0,0,0,0,None)])
        self.assertEqual(db.execute("PRAGMA foreign_key_check").fetchall(), [])
        # Idempotent create/seed must not alter existing settings/history.
        db.execute("UPDATE dream_journal_meta SET generation=7 WHERE singleton_id=1")
        migrate(db, CUR["m45"])
        self.assertEqual(metadata(db), [(1,0,7,0,0,0,None)])
        self.assertEqual(snapshot(db, OLD_TABLES), before)
        db.close()

    def test_04_actual_legacy_1_to_2_to_3_to_4_to_5_chain_preserves_history(self):
        db = db_with(v1_core_statements())
        self.assertNotIn("attachment_ids", columns(db, "message_nodes"))
        seed_core(db)
        original_messages = db.execute("SELECT id,conversation_id,parent_id,content,status,usage_json FROM message_nodes ORDER BY id").fetchall()
        migrate(db, CUR["m12"])
        self.assertEqual(db.execute("SELECT COUNT(*) FROM message_nodes WHERE attachment_ids='[]'").fetchone()[0], 5)
        seed_attachment(db)
        migrate(db, CUR["m23"])
        self.assertNotIn("pinned", columns(db, "memories"))
        seed_memory(db, None)
        migrate(db, CUR["m34"])
        self.assertEqual(db.execute("SELECT pinned FROM memories WHERE id='mem'").fetchone()[0], 0)
        db.execute("UPDATE memories SET pinned=1 WHERE id='mem'")
        before_v5 = snapshot(db, OLD_TABLES)
        migrate(db, CUR["m45"])
        self.assertEqual(snapshot(db, OLD_TABLES), before_v5)
        self.assertEqual(db.execute("SELECT id,conversation_id,parent_id,content,status,usage_json FROM message_nodes ORDER BY id").fetchall(), original_messages)
        self.require_new_tables(db)
        self.assertEqual(metadata(db), [(1,0,0,0,0,0,None)])
        self.assertEqual(db.execute("PRAGMA foreign_key_check").fetchall(), [])
        db.close()

    def test_05_composite_owner_foreign_key_and_revision_uniqueness(self):
        db = db_with(CUR["create"])
        self.require_new_tables(db)
        seed_core(db)
        index = [row for row in db.execute("PRAGMA index_list(message_nodes)") if row[1] == "idx_message_nodes_owner"]
        self.assertEqual(len(index), 1)
        self.assertEqual(index[0][2], 1)
        self.assertEqual([row[2] for row in db.execute("PRAGMA index_info(idx_message_nodes_owner)")], ["id","conversation_id"])
        fk = db.execute("PRAGMA foreign_key_list(dream_source_events)").fetchall()
        self.assertEqual({(row[2],row[3],row[4],row[6]) for row in fk},
            {("message_nodes","message_id","id","CASCADE"),("message_nodes","conversation_id","conversation_id","CASCADE")})
        insert_event(db)
        with self.assertRaises(sqlite3.IntegrityError):
            insert_event(db, conversation="c2", digest="c"*64)
        with self.assertRaises(sqlite3.IntegrityError):
            insert_event(db, message="not-present", digest="d"*64)
        with self.assertRaises(sqlite3.IntegrityError):
            insert_event(db)
        insert_event(db, digest="d"*64)
        insert_event(db, message="u2", conversation="c2")
        self.assertEqual(db.execute("SELECT COUNT(*) FROM dream_source_events").fetchone()[0], 3)
        self.assertEqual(db.execute("PRAGMA foreign_key_check").fetchall(), [])
        db.close()

    def test_06_autoincrement_never_reuses_deleted_sequence_and_cursor_gaps(self):
        db = db_with(CUR["create"])
        self.require_new_tables(db)
        seed_core(db)
        first = insert_event(db)
        second = insert_event(db, message="u2", conversation="c2")
        self.assertGreater(first, 0)
        self.assertGreater(second, first)
        db.execute("DELETE FROM message_nodes WHERE id='u1'")
        self.assertEqual(db.execute("SELECT sequence FROM dream_source_events ORDER BY sequence").fetchall(), [(second,)])
        third = insert_event(db, message="u3", conversation="c3")
        self.assertGreater(third, second)
        self.assertEqual(db.execute("SELECT sequence FROM dream_source_events WHERE sequence>? ORDER BY sequence LIMIT 1",(first,)).fetchall(), [(second,)])
        db.execute("DELETE FROM dream_source_events")
        fourth = insert_event(db, message="u2", conversation="c2", digest="d"*64)
        self.assertGreater(fourth, third)
        db.close()

    def test_07_invalid_metadata_hash_origin_and_numeric_shape_rejected(self):
        db = db_with(CUR["create"])
        self.require_new_tables(db)
        seed_core(db)
        for sql in (
            "UPDATE dream_journal_meta SET enabled=2",
            "UPDATE dream_journal_meta SET generation=1.5",
            "UPDATE dream_journal_meta SET generation=-1",
            "UPDATE dream_journal_meta SET historical_backfill_allowed=1",
            "UPDATE dream_journal_meta SET revision=-1",
            "UPDATE dream_journal_meta SET cursor=0.5",
            "INSERT INTO dream_journal_meta(singleton_id) VALUES(2)",
        ):
            with self.subTest(sql=sql), self.assertRaises(sqlite3.IntegrityError):
                db.execute(sql)
        with self.assertRaises(sqlite3.IntegrityError):
            db.execute("UPDATE dream_journal_meta SET active_batch_json=?", ("x"*65537,))
        for kw in (
            {"origin":"RESTORE"}, {"origin":"TEMPORARY"}, {"digest":"not-a-sha"},
            {"digest":"A"*64}, {"generation":-1}, {"generation":1.5},
        ):
            with self.subTest(case=kw), self.assertRaises(sqlite3.IntegrityError):
                insert_event(db, **kw)
        with self.assertRaises(sqlite3.IntegrityError):
            db.execute("""INSERT INTO dream_source_events(sequence,message_id,conversation_id,revision_hash,generation,origin)
                VALUES(-1,'u1','c1',?,5,'DURABLE_COMMIT')""", ("a"*64,))
        for kw in ({"digest":"oops"}, {"generation":-1}, {"seq":0}, {"outcome":"ACTIVE"}):
            with self.subTest(case=kw), self.assertRaises(sqlite3.IntegrityError):
                insert_terminal(db, **kw)
        self.assertEqual(metadata(db), [(1,0,0,0,0,0,None)])
        db.close()

    def test_08_terminal_fingerprint_and_active_ticket_survive_source_deletion(self):
        db = db_with(CUR["create"])
        self.require_new_tables(db)
        seed_core(db)
        seq = insert_event(db)
        insert_terminal(db, seq=seq)
        with self.assertRaises(sqlite3.IntegrityError):
            insert_terminal(db, seq=seq)
        # Independent immutable metadata ticket persists until an explicit
        # authoritative CAS disposition, rather than shrinking on source FK.
        ticket = json.dumps({"fingerprint":"c"*64,"event_seqs":[seq]})
        db.execute("UPDATE dream_journal_meta SET active_batch_json=?,revision=1",(ticket,))
        db.execute("DELETE FROM conversations WHERE id='c1'")
        self.assertEqual(db.execute("SELECT COUNT(*) FROM dream_source_events").fetchone()[0], 0)
        self.assertEqual(db.execute("SELECT fingerprint,last_sequence FROM dream_terminal_batches").fetchall(), [("b"*64,seq)])
        self.assertEqual(db.execute("SELECT active_batch_json FROM dream_journal_meta").fetchone()[0], ticket)
        self.assertEqual(db.execute("PRAGMA foreign_key_check").fetchall(), [])
        db.close()

    def test_09_real_sqlite_rollback_and_conditional_revision_shape(self):
        db = db_with(CUR["create"])
        self.require_new_tables(db)
        seed_core(db)
        db.execute("UPDATE dream_journal_meta SET enabled=1,generation=5")
        insert_terminal(db)
        ticket = json.dumps({"fingerprint":"c"*64,"event_seqs":[1]})
        # These statements are test-only transaction contracts, NOT an
        # already integrated app CAS or provider/budget write path.
        db.execute("BEGIN IMMEDIATE")
        try:
            insert_event(db)
            count = db.execute("""UPDATE dream_journal_meta SET revision=revision+1,active_batch_json=?
                WHERE singleton_id=1 AND revision=0 AND enabled=1 AND generation=5 AND active_batch_json IS NULL""",
                (ticket,)).rowcount
            self.assertEqual(count,1)
            with self.assertRaises(sqlite3.IntegrityError):
                insert_terminal(db) # duplicate fingerprint, fail whole transaction
        finally:
            db.execute("ROLLBACK")
        self.assertEqual(metadata(db), [(1,1,5,0,0,0,None)])
        self.assertEqual(db.execute("SELECT COUNT(*) FROM dream_source_events").fetchone()[0], 0)
        self.assertEqual(db.execute("SELECT COUNT(*) FROM dream_terminal_batches").fetchone()[0], 1)
        db.execute("BEGIN IMMEDIATE")
        try:
            insert_event(db)
            count = db.execute("""UPDATE dream_journal_meta SET revision=revision+1,active_batch_json=?
                WHERE singleton_id=1 AND revision=0 AND enabled=1 AND generation=5 AND active_batch_json IS NULL""",
                (ticket,)).rowcount
            self.assertEqual(count,1)
            db.execute("COMMIT")
        except BaseException:
            db.execute("ROLLBACK")
            raise
        stale = db.execute("UPDATE dream_journal_meta SET cursor=99,revision=revision+1 WHERE singleton_id=1 AND revision=0").rowcount
        self.assertEqual(stale,0)
        self.assertEqual(metadata(db), [(1,1,5,0,1,0,ticket)])
        db.close()

    def test_10_dormant_backup_like_direct_writes_and_overwrite_delete_have_no_enqueue_trigger(self):
        db = db_with(CUR["create"])
        self.require_new_tables(db)
        seed_all(db)
        self.assertEqual(metadata(db), [(1,0,0,0,0,0,None)])
        self.assertEqual(db.execute("SELECT COUNT(*) FROM dream_source_events").fetchone()[0], 0)
        insert_event(db)
        insert_terminal(db)
        # Same DELETE order as current BackupManager overwrite; native
        # BackupManager itself is NOT executed. This only checks the inert
        # default-OFF schema and FK cascade, not future enabled-job recovery.
        migrate(db, ["DELETE FROM " + t for t in (
            "message_nodes","conversations","models","api_profiles","memory_sources","memory_versions","memories","memory_tombstones"
        )])
        self.assertEqual(db.execute("SELECT COUNT(*) FROM dream_source_events").fetchone()[0], 0)
        self.assertEqual(db.execute("SELECT COUNT(*) FROM attachments").fetchone()[0], 0)
        self.assertEqual(metadata(db), [(1,0,0,0,0,0,None)])
        self.assertEqual(db.execute("SELECT COUNT(*) FROM dream_terminal_batches").fetchone()[0],1)
        seed_core(db) # direct imported old rows, no source trigger
        self.assertEqual(db.execute("SELECT COUNT(*) FROM dream_source_events").fetchone()[0],0)
        self.assertEqual(db.execute("PRAGMA foreign_key_check").fetchall(), [])
        db.close()


if __name__ == "__main__":
    unittest.main(argv=[sys.argv[0]], verbosity=2)
