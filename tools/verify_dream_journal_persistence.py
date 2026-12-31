#!/usr/bin/env python3
"""Execute ACTUAL emitted Kotlin SQL against isolated synthetic SQLite DBs.

Usage: python verify_dream_journal_persistence.py frozen_v5.json candidate.json
The frozen manifest is prior published v5 Kotlin emission; the candidate is the
compiled DreamJournalPersistenceProbe manifest. Ordinary message/attachment/
leaf writes in this fixture model the future native caller, not the actual
Android ordinary repository. Consent and journal writes MUST execute emitted
production statements (test-only inert-v5 staging for RED). No real user DB.
"""
import contextlib
import hashlib
import json
import sqlite3
import struct
import sys
import unittest
from pathlib import Path

OLD = json.loads(Path(sys.argv[1]).read_text())
CUR = json.loads(Path(sys.argv[2]).read_text())
assert OLD["version"] == 5
print("Host SQLite", sqlite3.sqlite_version, "baseline", OLD["version"], "candidate", CUR["version"], flush=True)

SCOPE = "dream_scope_consent"
RAW = "  Source fact café  \n"
OWNER_ROWS = ("c1", "c2")
OLD_TABLES = (
    "api_profiles","models","conversations","message_nodes","attachments",
    "memories","memory_versions","memory_sources","memory_tombstones",
    "dream_journal_meta","dream_source_events","dream_terminal_batches",
)

@contextlib.contextmanager
def tx(db):
    db.execute("BEGIN IMMEDIATE")
    try:
        yield
        db.execute("COMMIT")
    except BaseException:
        db.execute("ROLLBACK")
        raise

def make_db(manifest=CUR):
    db = sqlite3.connect(":memory:", isolation_level=None)
    db.execute("PRAGMA foreign_keys=ON")
    with tx(db):
        for sql in manifest["create"]:
            db.execute(sql)
    return db

def tables(db):
    return {r[0] for r in db.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")}

def statement(db, s):
    return db.execute(s["sql"], s["args"]).rowcount

def consent(db, plan):
    if plan is None:
        return False
    with tx(db):
        if statement(db, plan["advance"]) != 1:
            return False
        for s in plan["after"]:
            statement(db, s)
        return True

def append(db, plan):
    if plan is None:
        return 0
    count = statement(db, plan["insert"])
    if count:
        assert count == 1
        if statement(db, plan["advance"]) != 1:
            raise RuntimeError("Journal CAS failed; ordinary transaction must roll back")
    return count

def meta(db):
    return db.execute("""SELECT enabled,generation,historical_backfill_allowed,revision,cursor,active_batch_json
        FROM dream_journal_meta WHERE singleton_id=1""").fetchone()

def scope(db):
    return db.execute("SELECT conversation_id,allow_new,allow_history,updated_generation FROM dream_scope_consent ORDER BY conversation_id").fetchall()

def events(db):
    return db.execute("""SELECT sequence,message_id,conversation_id,revision_hash,generation,origin
        FROM dream_source_events ORDER BY sequence""").fetchall()

def digest(raw=RAW, updated=21, owner="c1", msg="u", parent=None):
    fields = ("dream-source-v2",msg,owner,"absent-parent" if parent is None else "present-parent",
              parent or "", "USER","COMPLETED","20",str(updated),raw)
    # Independent literal oracle: each exact UTF-8 field gets unsigned 4-byte big-endian length.
    h = hashlib.sha256()
    for field in fields:
        b = field.encode()
        h.update(struct.pack(">I",len(b)))
        h.update(b)
    return h.hexdigest()

def seed_conversations(db):
    db.executemany("""INSERT INTO conversations(id,title,created_at,updated_at)
        VALUES(?,?,1,2)""", [(x,"Synthetic "+x) for x in OWNER_ROWS])

def insert_user(db, owner="c1", message="u", raw=RAW, role="USER", status="COMPLETED", attachment_ids="[]"):
    db.execute("""INSERT INTO message_nodes(id,conversation_id,role,content,status,created_at,updated_at,attachment_ids)
        VALUES(?,?,?,?,?,20,21,?)""",(message,owner,role,raw,status,attachment_ids))

def insert_assistant_leaf(db, owner="c1", message="u"):
    db.execute("""INSERT INTO message_nodes(id,conversation_id,parent_id,role,content,status,created_at,updated_at)
        VALUES('r',?,?,'ASSISTANT','','PENDING',22,22)""",(owner,message))
    db.execute("UPDATE conversations SET active_leaf_id='r',updated_at=22 WHERE id=?", (owner,))

def attachment(db, message="u", owner="c1"):
    db.execute("""INSERT INTO attachments(id,conversation_id,message_id,display_name,mime_type,size_bytes,local_path,created_at)
        VALUES('att',?,?,'synthetic.png','image/png',42,'/fixture/synthetic.png',20)""",(owner,message))

def configure(db, enabled=1, history=1, new_grant=1, old_grant=1, generation=5, revision=7, owner="c1"):
    # Synthetic authoritative preexisting authorization snapshot; actual grant write behavior is tested separately.
    db.execute("UPDATE dream_journal_meta SET enabled=?,historical_backfill_allowed=?,generation=?,revision=?",
        (enabled,history,generation,revision))
    if new_grant or old_grant:
        db.execute("INSERT INTO dream_scope_consent(conversation_id,allow_new,allow_history,updated_generation) VALUES(?,?,?,?)",
            (owner,new_grant,old_grant,generation))

def old_snapshot(db):
    return {t: sorted(db.execute("SELECT * FROM " + t).fetchall(), key=repr) for t in OLD_TABLES}

class PersistenceContract(unittest.TestCase):
    def db(self, **kw):
        db = make_db()
        self.addCleanup(db.close)
        self.assertIn(SCOPE,tables(db),"actual candidate missing durable per-conversation consent")
        seed_conversations(db)
        configure(db, **kw)
        return db

    def test_01_additive_migration_retains_every_v5_statement_and_row(self):
        self.assertEqual(CUR["version"],6)
        self.assertTrue(CUR["m56"])
        for k in ("m12","m23","m34","m45"):
            self.assertEqual(CUR[k],OLD[k])
        self.assertEqual(CUR["create"],OLD["create"]+CUR["m56"])
        db=make_db(OLD)
        self.addCleanup(db.close)
        seed_conversations(db)
        insert_user(db)
        attachment(db)
        insert_assistant_leaf(db)
        db.execute("""INSERT INTO memories(id,scope_type,scope_id,category,content,normalized_content,created_at,updated_at,pinned)
            VALUES('mem','CONVERSATION','c1','FACT','Fact','fact',1,2,1)""")
        db.execute("INSERT INTO memory_versions(memory_id,version,content,category,status,changed_at) VALUES('mem',1,'Fact','FACT','ACTIVE',2)")
        db.execute("INSERT INTO memory_sources(memory_id,conversation_id,message_id) VALUES('mem','c1','u')")
        db.execute("INSERT INTO memory_tombstones(memory_id,content_hash,deleted_at) VALUES('gone',?,3)",("f"*64,))
        db.execute("INSERT INTO dream_source_events(message_id,conversation_id,revision_hash,generation,origin) VALUES('u','c1',?,0,'DURABLE_COMMIT')", ("a"*64,))
        db.execute("INSERT INTO dream_terminal_batches(fingerprint,generation,last_sequence,outcome) VALUES(?,0,1,'DISCARDED')", ("b"*64,))
        before=old_snapshot(db)
        with tx(db):
            for s in CUR["m56"]: db.execute(s)
        self.assertEqual(old_snapshot(db),before)
        self.assertEqual(meta(db),(0,0,0,0,0,None))
        self.assertEqual(scope(db),[])
        self.assertEqual(db.execute("PRAGMA foreign_key_check").fetchall(),[])

    def test_02_default_off_and_no_implicit_import_or_temp_triggers(self):
        db=make_db()
        self.addCleanup(db.close)
        seed_conversations(db)
        self.assertEqual(meta(db),(0,0,0,0,0,None))
        self.assertEqual(scope(db) if SCOPE in tables(db) else None,[])
        insert_user(db)
        insert_assistant_leaf(db)
        self.assertEqual(events(db),[])
        self.assertEqual(db.execute("SELECT name FROM sqlite_master WHERE type='trigger'").fetchall(),[])
        self.assertIsNone(CUR["offPlan"])
        self.assertIsNone(CUR["temporary"])
        self.assertIsNone(CUR["restore"])

    def test_03_global_and_scope_consent_cas_distinct_history_and_revocation(self):
        db=make_db()
        self.addCleanup(db.close)
        seed_conversations(db)
        self.assertTrue(consent(db,CUR["globalEnable"]))
        self.assertEqual(meta(db),(1,1,0,1,0,None))
        self.assertEqual(scope(db),[]) # enabled alone grants no conversation
        self.assertFalse(consent(db,CUR["scopeHistoryDenied"]))
        self.assertTrue(consent(db,CUR["scopeNew"]))
        self.assertEqual(scope(db),[("c1",1,0,2)])
        self.assertEqual(meta(db),(1,2,0,2,0,None))
        self.assertFalse(consent(db,CUR["scopeMissing"]))
        self.assertFalse(consent(db,CUR["scopeNew"])) # stale CAS
        self.assertTrue(consent(db,CUR["enableHistory"]))
        self.assertEqual(scope(db),[("c1",1,0,2)]) # global history flag grants nothing per scope
        self.assertTrue(consent(db,CUR["scopeHistory"]))
        self.assertEqual(scope(db),[("c1",1,1,4)])
        self.assertTrue(consent(db,CUR["revokeHistory"]))
        self.assertEqual(scope(db),[("c1",1,0,5)])
        self.assertTrue(consent(db,CUR["off"]))
        self.assertEqual(meta(db),(0,6,0,6,0,None))
        self.assertEqual(scope(db),[])
        self.assertTrue(consent(db,CUR["reenable"]))
        self.assertEqual(meta(db),(1,7,0,7,0,None))
        self.assertEqual(scope(db),[]) # OFF -> ON cannot revive old scope grants

    def test_04_ordinary_user_save_and_event_cas_in_same_real_sqlite_transaction(self):
        db=self.db()
        with tx(db):
            insert_user(db)
            insert_assistant_leaf(db)
            self.assertEqual(append(db,CUR["normal"]),1)
        self.assertEqual(events(db),[(1,"u","c1",digest(),5,"DURABLE_COMMIT")])
        self.assertEqual(meta(db),(1,5,1,8,0,None))
        self.assertEqual(db.execute("SELECT active_leaf_id FROM conversations WHERE id='c1'").fetchone(),("r",))
        self.assertEqual(db.execute("SELECT role,status FROM message_nodes ORDER BY id").fetchall(),
            [("ASSISTANT","PENDING"),("USER","COMPLETED")])

    def test_05_duplicate_is_noop_and_new_raw_revision_monotonic(self):
        db=self.db()
        insert_user(db)
        self.assertEqual(append(db,CUR["normal"]),1)
        self.assertEqual(append(db,CUR["duplicate"]),0)
        self.assertEqual(meta(db)[3],8)
        db.execute("UPDATE message_nodes SET content='New revision',updated_at=22 WHERE id='u'")
        self.assertEqual(append(db,CUR["edited"]),1)
        self.assertEqual(events(db),[(1,"u","c1",digest(),5,"DURABLE_COMMIT"),
            (2,"u","c1",digest("New revision",22),5,"DURABLE_COMMIT")])
        self.assertEqual(meta(db)[3],9)

    def test_06_sql_rechecks_accepted_snapshot_against_actual_owner_role_status_raw_fields(self):
        for field,value in (("conversation_id","c2"),("role","ASSISTANT"),("role","FUTURE_ROLE"),
                            ("status","PENDING"),("content","Changed"),("updated_at",22),
                            ("created_at",19),("parent_id","different"),("attachment_ids","bad-json")):
            with self.subTest(field=field,value=value):
                db=self.db()
                insert_user(db)
                db.execute("UPDATE message_nodes SET "+field+"=? WHERE id='u'",(value,))
                self.assertEqual(append(db,CUR["normal"]),0)
                self.assertEqual(events(db),[])
                self.assertEqual(meta(db)[3],7)
                self.assertIsNotNone(CUR["normal"],"test must exercise actual append statement")
        db=self.db()
        insert_user(db)
        self.assertEqual(append(db,CUR["wrongOwner"]),0) # alternate owner snapshot cannot authorize actual c1
        self.assertEqual(events(db),[])

    def test_07_sql_rechecks_actual_consent_and_separate_history_grants(self):
        for kw in ({"enabled":0,"history":0}, {"new_grant":0,"old_grant":0},
                   {"new_grant":0}, {"generation":6}, {"revision":8}, {"owner":"c2"}):
            with self.subTest(case=kw):
                db=self.db(**kw)
                insert_user(db)
                self.assertEqual(append(db,CUR["normal"]),0)
                self.assertEqual(events(db),[])
                self.assertIsNotNone(CUR["normal"])
        for kw in ({"history":0},{"old_grant":0},{"old_grant":0,"new_grant":0}):
            with self.subTest(historical=kw):
                db=self.db(**kw)
                insert_user(db)
                self.assertEqual(append(db,CUR["historical"]),0)
                self.assertEqual(events(db),[])
                self.assertIsNotNone(CUR["historical"])
        db=self.db(new_grant=0,old_grant=1)
        insert_user(db)
        self.assertEqual(append(db,CUR["historical"]),1)
        self.assertEqual(events(db)[0][-1],"HISTORICAL_BACKFILL")

    def test_08_local_eligibility_does_not_launder_sensitive_temp_restore_bad_raw_or_history(self):
        self.assertIsNotNone(CUR["normal"])
        for name in ("inactive","unresolvedHistory","historyNotAllowed","assistant","unknownRole",
                     "pending","attachment","corruptAttachments","credential","badUtf16","blank",
                     "offPlan","noScope","staleGeneration","restore","temporary","revisionOverflow"):
            with self.subTest(case=name):
                self.assertIsNone(CUR[name])
        self.assertIsNotNone(CUR["unresolvedNew"]) # actual earlier insertion gap may queue, claim must later resolve active branch

    def test_09_actual_attachments_reject_dream_without_losing_ordinary_message_or_leaf(self):
        db=self.db()
        # Raw malformed old row even with apparently empty JSON cannot bypass actual attachment existence.
        with tx(db):
            insert_user(db)
            attachment(db)
            insert_assistant_leaf(db)
            self.assertEqual(append(db,CUR["normal"]),0)
        self.assertEqual(db.execute("SELECT message_id FROM attachments").fetchall(),[("u",)])
        self.assertEqual(db.execute("SELECT active_leaf_id FROM conversations WHERE id='c1'").fetchone(),("r",))
        self.assertEqual(events(db),[])
        self.assertEqual(meta(db)[3],7)
        self.assertIsNotNone(CUR["normal"])

    def test_10_real_sqlite_cas_failure_rolls_back_whole_ordinary_turn(self):
        db=self.db()
        plan=CUR["normal"]
        self.assertIsNotNone(plan)
        with self.assertRaisesRegex(RuntimeError,"CAS"):
            with tx(db):
                insert_user(db)
                insert_assistant_leaf(db)
                self.assertEqual(statement(db,plan["insert"]),1)
                # Intervening same-writer change deliberately invalidates the expected revision.
                db.execute("UPDATE dream_journal_meta SET revision=8")
                if statement(db,plan["advance"]) != 1:
                    raise RuntimeError("CAS failure")
        self.assertEqual(db.execute("SELECT COUNT(*) FROM message_nodes").fetchone(),(0,))
        self.assertEqual(db.execute("SELECT active_leaf_id,updated_at FROM conversations WHERE id='c1'").fetchone(),(None,2))
        self.assertEqual(events(db),[])
        self.assertEqual(meta(db)[3],7)
        # A transactional failure must not advance SQLite event allocator either.
        with tx(db):
            insert_user(db)
            self.assertEqual(append(db,plan),1)
        self.assertEqual(events(db)[0][0],1)

    def test_11_scope_delete_revocation_and_import_recreated_id_does_not_inherit_permission(self):
        db=self.db()
        insert_user(db)
        self.assertTrue(consent(db,CUR["scopeRevoke"]))
        self.assertEqual(meta(db),(1,6,1,8,0,None))
        self.assertEqual(append(db,CUR["normal"]),0)
        self.assertEqual(events(db),[])
        db.execute("DELETE FROM conversations WHERE id='c1'")
        self.assertEqual(scope(db),[])
        db.execute("INSERT INTO conversations(id,title,created_at,updated_at) VALUES('c1','Imported',1,2)")
        insert_user(db)
        self.assertEqual(events(db),[])
        self.assertEqual(scope(db),[])
        self.assertEqual(db.execute("PRAGMA foreign_key_check").fetchall(),[])

    def test_12_scope_constraints_and_overflow_fail_closed(self):
        db=self.db()
        for sql in ("UPDATE dream_scope_consent SET allow_new=2","UPDATE dream_scope_consent SET allow_history=1.5",
                    "UPDATE dream_scope_consent SET updated_generation=-1",
                    "INSERT INTO dream_scope_consent(conversation_id,allow_new) VALUES('absent',1)"):
            with self.subTest(sql=sql), self.assertRaises(sqlite3.IntegrityError): db.execute(sql)
        for k in ("invalidEnableHistory","overflowGlobal","overflowScope"):
            self.assertIsNone(CUR[k])
        db.execute("UPDATE dream_journal_meta SET revision=9223372036854775807")
        self.assertFalse(consent(db,CUR["scopeRevoke"]))
        self.assertEqual(meta(db)[3],9223372036854775807)

if __name__ == "__main__":
    unittest.main(argv=[sys.argv[0]], verbosity=2)
