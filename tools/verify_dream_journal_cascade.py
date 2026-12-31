#!/usr/bin/env python3
"""Bridge actual v5 emitted DDL + real SQLite FK cascade to actual pure journal.

Usage: python verify_dream_journal_cascade.py actual_candidate_v5.json java <...> DreamJournalCascadeProbe
The Java command invokes the compiled test-only Kotlin probe, not a mock.
Initial ticket and source hashes come from actual pure production admission/
prepare; immutable active ticket + live source event list are reconstructed
from real SQLite metadata after deletion. No app/native DB transaction/provider.
"""
import json
import sqlite3
import subprocess
import sys
import unittest
from pathlib import Path

manifest = json.loads(Path(sys.argv[1]).read_text())
assert manifest["version"] in (5, 6)
command = sys.argv[2:]


def probe(mode, value=None):
    result = subprocess.run(
        command + [mode], input=None if value is None else json.dumps(value)+"\n",
        text=True, check=True, capture_output=True,
    )
    return json.loads(result.stdout)


class ActualCascade(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        initial = probe("prepare")
        db = sqlite3.connect(":memory:", isolation_level=None)
        db.execute("PRAGMA foreign_keys=ON")
        for ddl in manifest["create"]:
            db.execute(ddl)
        db.executemany("INSERT INTO conversations(id,title,created_at,updated_at,active_leaf_id) VALUES(?,?,?,?,?)",
            [("c1","synthetic",1,1,"u2"),("c2","synthetic",1,1,"u3")])
        db.executemany("""INSERT INTO message_nodes(id,conversation_id,parent_id,role,content,status,created_at,updated_at)
            VALUES(?,?,?,'USER',?,'COMPLETED',0,0)""",
            [("u1","c1",None,"Synthetic durable source one"),
             ("u2","c1","u1","Synthetic durable source two"),
             ("u3","c2",None,"Synthetic durable source three")])
        for e in initial["events"]:
            k=e["key"]
            seq=db.execute("""INSERT INTO dream_source_events(message_id,conversation_id,revision_hash,generation,origin)
                VALUES(?,?,?,?,?)""",(k["messageId"],k["conversationId"],k["revisionHash"],e["generation"],e["origin"])).lastrowid
            assert seq==e["sequence"]
        db.execute("UPDATE dream_journal_meta SET enabled=1,generation=9,revision=?,cursor=?,active_batch_json=?",
            (initial["revision"],initial.get("cursor",0),json.dumps(initial["activeBatch"])))
        # Real FK cascade, not deleting a row from a made up pure object.
        db.execute("DELETE FROM message_nodes WHERE id='u1'")
        actual_rows=db.execute("""SELECT sequence,message_id,conversation_id,revision_hash,generation,origin
            FROM dream_source_events ORDER BY sequence""").fetchall()
        cls.sequences=[r[0] for r in actual_rows]
        meta=db.execute("SELECT revision,cursor,active_batch_json FROM dream_journal_meta").fetchone()
        next_seq=db.execute("SELECT seq+1 FROM sqlite_sequence WHERE name='dream_source_events'").fetchone()[0]
        active=json.loads(meta[2])
        cls.ticket_sequences=[e["sequence"] for e in active["events"]]
        cls.foreign_errors=db.execute("PRAGMA foreign_key_check").fetchall()
        state={
            "revision":meta[0],"cursor":meta[1],"nextSequence":next_seq,
            "events":[{
                "sequence":seq,"key":{"messageId":mid,"conversationId":cid,"revisionHash":rev},
                "generation":gen,"origin":origin,
            } for seq,mid,cid,rev,gen,origin in actual_rows],
            "activeBatch":active,
            "terminalFingerprints":[r[0] for r in db.execute("SELECT fingerprint FROM dream_terminal_batches")],
        }
        # evaluate-cascade uses real typed/budget/journal operations; no DB
        # writes are presented as an integrated production commit.
        cls.result=probe("evaluate-cascade",state)
        db.close()

    def test_actual_sql_cascade_preserves_independent_ticket(self):
        self.assertEqual(self.sequences,[2,3])
        self.assertEqual(self.ticket_sequences,[1,2])
        self.assertEqual(self.foreign_errors,[])

    def test_deleted_source_rejects_commit_even_with_stale_found_lookup(self):
        self.assertEqual(self.result["commit"],"STALE_SOURCE")

    def test_uncertain_terminal_discard_advances_only_ticket_then_next_live_event(self):
        self.assertEqual(self.result["discard"],"DISCARDED")
        self.assertEqual(self.result["cursor"],2)
        self.assertEqual(self.result["next_sequences"],[3])


if __name__ == "__main__":
    unittest.main(argv=[sys.argv[0]],verbosity=2)
