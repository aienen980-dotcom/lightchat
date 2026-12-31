#!/usr/bin/env python3
"""Actual emitted SQLite native-read/overwrite SQL contract, synthetic DB ONLY.

Usage: python verify_dream_journal_native_sql.py actual_compiled_manifest.json
Statement application simulates the native repository transaction boundary;
it is not evidence that Android SQLiteDatabase or BackupManager was executed.
First v6 SQL slice is already real; staged RED adds no new read/reset behavior.
"""
import contextlib
import hashlib
import json
import sqlite3
import struct
import sys
import unittest
from pathlib import Path

M=json.loads(Path(sys.argv[1]).read_text())
assert M["version"] == 6
print("Host SQLite",sqlite3.sqlite_version,"actual v6 native SQL contract",flush=True)
RAW="  Source fact café  \n"

@contextlib.contextmanager
def tx(db):
    db.execute("BEGIN IMMEDIATE")
    try:
        yield
        db.execute("COMMIT")
    except BaseException:
        db.execute("ROLLBACK")
        raise

def query(db,stmt):
    if stmt is None: return []
    return db.execute(stmt["sql"],stmt["args"]).fetchall()

def change_in_tx(db,plan):
    if plan is None: return False
    s=plan["advance"]
    if db.execute(s["sql"],s["args"]).rowcount != 1: return False
    for s in plan["after"]: db.execute(s["sql"],s["args"])
    return True

def append_in_tx(db,plan):
    if plan is None: return False
    s=plan["insert"]
    if db.execute(s["sql"],s["args"]).rowcount != 1: return False
    s=plan["advance"]
    if db.execute(s["sql"],s["args"]).rowcount != 1: raise RuntimeError("CAS failed")
    return True

def db():
    c=sqlite3.connect(":memory:",isolation_level=None)
    c.execute("PRAGMA foreign_keys=ON")
    with tx(c):
        for s in M["create"]: c.execute(s)
    return c

def conv(c, k):
    c.execute("INSERT INTO conversations(id,title,created_at,updated_at) VALUES(?,?,1,2)",(k,"Synthetic "+k))

def user(c, id="u", owner="c1", body=RAW, role="USER", status="COMPLETED", attachment_json="[]", at=(20,21)):
    c.execute("""INSERT INTO message_nodes(id,conversation_id,role,content,status,created_at,updated_at,attachment_ids)
        VALUES(?,?,?,?,?,?,?,?)""",(id,owner,role,body,status,*at,attachment_json))

def fixture(c, enabled=1, history=1, new=1, old=1, scope=True):
    conv(c,"c1"); conv(c,"c2")
    user(c)
    c.execute("UPDATE dream_journal_meta SET enabled=?,generation=5,historical_backfill_allowed=?,revision=7",(enabled,history))
    if scope:
        c.execute("INSERT INTO dream_scope_consent(conversation_id,allow_new,allow_history,updated_generation) VALUES('c1',?,?,5)",(new,old))

def meta(c):
    return c.execute("""SELECT enabled,generation,historical_backfill_allowed,revision,cursor,active_batch_json
        FROM dream_journal_meta""").fetchone()

def seq(c):
    return c.execute("SELECT COALESCE((SELECT seq FROM sqlite_sequence WHERE name='dream_source_events'),0)").fetchone()[0]

def ids(c):
    return c.execute("SELECT id FROM message_nodes ORDER BY id").fetchall()

def events(c):
    return c.execute("SELECT sequence,message_id,conversation_id,revision_hash,generation,origin FROM dream_source_events ORDER BY sequence").fetchall()

def rules(c):
    return c.execute("SELECT * FROM dream_scope_consent ORDER BY conversation_id").fetchall()

def terminals(c):
    return c.execute("SELECT * FROM dream_terminal_batches").fetchall()

def hash_oracle():
    fields=("dream-source-v2","u","c1","absent-parent","","USER","COMPLETED","20","21",RAW)
    h=hashlib.sha256()
    for f in fields:
        b=f.encode(); h.update(struct.pack(">I",len(b))); h.update(b)
    return h.hexdigest()

def seed_operational(c):
    fixture(c)
    # Synthetic prior operational rows, including a deleted-sequence gap and
    # immutable independent terminal. Current application has no live Worker/budget ledger.
    for digest in (hash_oracle(),"b"*64,"c"*64):
        c.execute("""INSERT INTO dream_source_events(message_id,conversation_id,revision_hash,generation,origin)
            VALUES('u','c1',?,5,'DURABLE_COMMIT')""",(digest,))
    c.execute("DELETE FROM dream_source_events WHERE sequence=3")
    c.execute("""INSERT INTO dream_terminal_batches(fingerprint,generation,last_sequence,outcome)
        VALUES(?,4,1,'DISCARDED')""",("d"*64,))
    c.execute("UPDATE dream_journal_meta SET cursor=1,active_batch_json=?",('{"fingerprint":"synthetic"}',))

def snapshot(c):
    return meta(c),events(c),rules(c),terminals(c),ids(c),seq(c),c.execute("SELECT id FROM conversations ORDER BY id").fetchall()

class NativeSqlContract(unittest.TestCase):
    def make(self):
        c=db(); self.addCleanup(c.close); return c

    def test_01_default_off_and_exact_metadata_read(self):
        c=self.make()
        self.assertEqual(query(c,M["readMeta"]),[(0,0,0,0,0,None)])
        c.execute("UPDATE dream_journal_meta SET generation=12,revision=19")
        self.assertEqual(query(c,M["readMeta"]),[(0,12,0,19,0,None)])

    def test_02_eligible_ordinary_query_returns_exact_actual_raw_row_only(self):
        c=self.make(); fixture(c)
        rows=query(c,M["ordinary"])
        self.assertEqual(len(rows),1)
        # Expected raw SQL message_nodes column ordering is defined by actual
        # prior schema; independently inspect stored row to compare lossless content.
        self.assertEqual(rows,c.execute("SELECT * FROM message_nodes WHERE id='u' AND conversation_id='c1'").fetchall())
        self.assertIn(RAW,rows[0])
        self.assertEqual(query(c,M["wrongOwner"]),[])
        self.assertEqual(query(c,M["staleEpoch"]),[])
        self.assertEqual(query(c,M["staleRevision"]),[])
        self.assertIsNone(M["invalidId"])
        self.assertIsNone(M["overflowRead"])

    def test_03_actual_query_excludes_scope_off_history_only_wrong_role_status_and_attachments(self):
        self.assertIsNotNone(M["ordinary"])
        for kw in ({"enabled":0,"history":0},{"scope":False},{"new":0}):
            with self.subTest(case=kw):
                c=self.make(); fixture(c,**kw)
                self.assertEqual(query(c,M["ordinary"]),[])
        for col,val in (("role","ASSISTANT"),("role","FUTURE_ROLE"),("status","PENDING"),("attachment_ids","bad-json")):
            with self.subTest(column=col,value=val):
                c=self.make(); fixture(c)
                c.execute("UPDATE message_nodes SET "+col+"=? WHERE id='u'",(val,))
                self.assertEqual(query(c,M["ordinary"]),[])
        c=self.make(); fixture(c)
        c.execute("""INSERT INTO attachments(id,conversation_id,message_id,display_name,mime_type,size_bytes,local_path,created_at)
            VALUES('a','c1','u','synthetic.png','image/png',12,'/synthetic/path',20)""")
        self.assertEqual(query(c,M["ordinary"]),[])
        c=self.make(); fixture(c)
        c.execute("UPDATE dream_scope_consent SET updated_generation=6")
        self.assertEqual(query(c,M["ordinary"]),[]) # impossible future authority fails closed

    def test_04_duplicate_probe_matches_exact_owner_hash_only_without_mutation(self):
        c=self.make(); seed_operational(c)
        before=snapshot(c)
        self.assertEqual(query(c,M["duplicate"]),[(1,)])
        self.assertEqual(query(c,M["duplicateWrongOwner"]),[])
        self.assertEqual(query(c,M["duplicateChangedHash"]),[])
        self.assertIsNone(M["duplicateInvalidHash"])
        self.assertEqual(snapshot(c),before)

    def test_05_overwrite_revokes_clears_pending_but_preserves_terminal_and_allocator(self):
        c=self.make(); seed_operational(c)
        old_terminal=terminals(c)
        self.assertEqual(seq(c),3)
        with tx(c):
            self.assertTrue(change_in_tx(c,M["reset"]))
            self.assertEqual(meta(c),(0,6,0,8,3,None))
            self.assertEqual(events(c),[])
            self.assertEqual(rules(c),[])
            self.assertEqual(terminals(c),old_terminal)
            # Simulate existing BackupManager replacement writes in the same
            # transaction, not a real invocation of the Android implementation.
            c.execute("DELETE FROM message_nodes"); c.execute("DELETE FROM conversations")
            conv(c,"c1"); user(c)
        self.assertEqual(meta(c),(0,6,0,8,3,None))
        self.assertEqual(ids(c),[("u",)])
        self.assertEqual(events(c),[]) # direct restored history never enqueues
        self.assertEqual(seq(c),3)
        self.assertEqual(terminals(c),old_terminal)
        with tx(c):
            self.assertTrue(change_in_tx(c,M["reenable"]))
            self.assertEqual(rules(c),[])
            self.assertTrue(change_in_tx(c,M["grant"]))
            user(c,id="new",body="New authorized source",at=(30,30))
            self.assertTrue(append_in_tx(c,M["newAppend"]))
        self.assertEqual([(e[0],e[1]) for e in events(c)],[(4,"new")])
        self.assertEqual(meta(c),(1,8,0,11,3,None))

    def test_06_overwrite_failure_rolls_back_actual_metadata_permissions_event_and_history(self):
        c=self.make(); seed_operational(c)
        before=snapshot(c)
        self.assertIsNotNone(M["reset"])
        with self.assertRaises(sqlite3.IntegrityError):
            with tx(c):
                self.assertTrue(change_in_tx(c,M["reset"]))
                c.execute("DELETE FROM message_nodes"); c.execute("DELETE FROM conversations")
                conv(c,"c1"); user(c)
                conv(c,"c1") # intentional actual replacement failure
        self.assertEqual(snapshot(c),before)
        self.assertEqual(c.execute("PRAGMA foreign_key_check").fetchall(),[])

    def test_07_stale_overflow_and_inconsistent_cursor_never_clear_data(self):
        c=self.make(); seed_operational(c); before=snapshot(c)
        self.assertIsNotNone(M["reset"])
        with tx(c):
            self.assertFalse(change_in_tx(c,M["staleReset"]))
        self.assertEqual(snapshot(c),before)
        self.assertIsNone(M["overflowReset"])
        c.execute("UPDATE dream_journal_meta SET cursor=99")
        corrupt=snapshot(c)
        with tx(c):
            self.assertFalse(change_in_tx(c,M["reset"])) # cursor above sequence allocator is not a safe reset snapshot
        self.assertEqual(snapshot(c),corrupt)

    def test_08_direct_merge_and_conversation_deletion_never_resurrect_scope_or_event(self):
        c=self.make(); seed_operational(c)
        before=(meta(c),events(c),rules(c),terminals(c),seq(c))
        with tx(c):
            conv(c,"imported"); user(c,id="imported-user",owner="imported")
        self.assertEqual((meta(c),events(c),rules(c),terminals(c),seq(c)),before)
        # Actual ON DELETE cascade removes existing grant, not just an already
        # revoked row. Recreating the same conversation ID cannot inherit it.
        self.assertEqual(rules(c),[("c1",1,1,5)])
        with tx(c):
            c.execute("DELETE FROM conversations WHERE id='c1'")
            conv(c,"c1"); user(c)
        self.assertEqual(rules(c),[])
        self.assertEqual(events(c),[])
        self.assertEqual(query(c,M["ordinary"]),[])
        self.assertEqual(terminals(c),before[3])
        with self.assertRaises(sqlite3.IntegrityError):
            c.execute("INSERT INTO dream_scope_consent(conversation_id,allow_new,allow_history,updated_generation) VALUES('missing',1,0,5)")
        self.assertEqual(c.execute("PRAGMA foreign_key_check").fetchall(),[])

if __name__=="__main__": unittest.main(argv=[sys.argv[0]],verbosity=2)
