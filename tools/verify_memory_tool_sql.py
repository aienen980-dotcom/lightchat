#!/usr/bin/env python3
"""Run exact emitted Kotlin tool-candidate SQL against a synthetic host SQLite database."""
import argparse
import json
import sqlite3
import subprocess
import unittest

PARSER=argparse.ArgumentParser()
PARSER.add_argument("--classpath",required=True)
PARSER.add_argument("--java",default="java")
ARGS=PARSER.parse_args()
PROC=None

def probe(op,**kw):
    PROC.stdin.write(json.dumps(dict(op=op,**kw),ensure_ascii=False)+"\n")
    PROC.stdin.flush()
    line=PROC.stdout.readline()
    if not line:
        raise RuntimeError("Kotlin SQL probe stopped")
    return json.loads(line)

class MemoryToolSqlContract(unittest.TestCase):
    def setUp(self):
        self.db=sqlite3.connect(":memory:")
        self.db.row_factory=sqlite3.Row
        for ddl in probe("schema"):
            self.db.execute(ddl)
        self.now=1000

    def tearDown(self):
        self.db.close()

    def insert(self, rows):
        # Rows: id, text, scope, scopeId, sensitivity, status, expiry, pinned
        norms=probe("normalize",contents=[r[1] for r in rows])
        self.db.executemany(
            """INSERT INTO memories(id,content,normalized_content,scope_type,scope_id,
               sensitivity,status,valid_until,pinned,category,created_at,updated_at,importance)
               VALUES(?,?,?,?,?,?,?,?,?,'FACT',1,1,3)""",
            [(r[0],r[1],n,*r[2:]) for r,n in zip(rows,norms)],
        )

    def query(self,q,conv="c"):
        stmt=probe("query",query=q,conversation=conv,now=self.now)
        return None if stmt is None else self.db.execute(stmt["sql"],stmt["args"]).fetchall()

    def row(self,id,text="alpha",scope="GLOBAL",sid="",sensitivity="NORMAL",
            status="ACTIVE",expiry=None,pinned=0):
        return (id,text,scope,sid,sensitivity,status,expiry,pinned)

    def test_only_normal_current_global_matching_active_unexpired(self):
        self.insert([
            self.row("global"),self.row("current",scope="CONVERSATION",sid="c"),
            self.row("personal",sensitivity="PERSONAL"),self.row("sensitive",sensitivity="SENSITIVE"),
            self.row("unknown",sensitivity="BOGUS"),self.row("foreign",scope="CONVERSATION",sid="d"),
            self.row("assistant",scope="ASSISTANT",sid="p"),self.row("badglobal",sid="c"),
            self.row("archived",status="ARCHIVED"),self.row("pending",status="PENDING_REVIEW"),
            self.row("deleted",status="DELETED"),self.row("equal",expiry=1000),self.row("past",expiry=999),
            self.row("future",expiry=1001),self.row("pinned_miss",text="unrelated",pinned=1),
        ])
        self.db.set_authorizer(lambda action,arg1,*_: sqlite3.SQLITE_DENY
            if action==sqlite3.SQLITE_READ and arg1=="memory_sources" else sqlite3.SQLITE_OK)
        self.assertEqual({"global","current","future"},{r["id"] for r in self.query("alpha")})

    def test_bounded_candidates_not_full_table_and_deterministic(self):
        self.insert([self.row(f"record-{i:03d}") for i in range(300)])
        first=[r["id"] for r in self.query("alpha")]
        second=[r["id"] for r in self.query("alpha")]
        self.assertEqual(128,len(first))
        self.assertEqual(first,second)
        self.assertEqual(sorted(first),first)

    def test_empty_invalid_and_overlarge_terms_do_not_run_sql(self):
        self.insert([self.row("pinned",pinned=1)])
        self.assertIsNone(self.query(""))
        self.assertIsNone(self.query("alpha",conv=""))
        self.assertIsNone(self.query(" ".join(f"term{i}" for i in range(33))))

    def test_scope_and_term_are_bound_literal(self):
        self.insert([self.row("hit","alpha",scope="CONVERSATION",sid="c' OR 1=1 --"),
                     self.row("no","alpha",scope="CONVERSATION",sid="c"),
                     self.row("bad","alpha",scope="ASSISTANT",sid="p")])
        self.assertEqual({"hit"},{r["id"] for r in self.query("alpha",conv="c' OR 1=1 --")})

    def test_actual_tombstone_lookup_is_bounded_and_exact(self):
        h1,h2,h3=probe("hash",contents=["alpha","beta","gamma"])
        self.db.executemany("INSERT INTO memory_tombstones(memory_id,content_hash,deleted_at) VALUES(?,?,1)",
                          [("deleted1",h1),("deleted2",h2)])
        s=probe("tombstones",hashes=[h1,h3])
        self.assertIsNotNone(s)
        self.assertEqual({h1},{r["content_hash"] for r in self.db.execute(s["sql"],s["args"])})
        self.assertIsNone(probe("tombstones",hashes=[]))
        self.assertIsNone(probe("tombstones",hashes=[f"{i:064x}" for i in range(129)]))

if __name__=="__main__":
    PROC=subprocess.Popen([ARGS.java,"-cp",ARGS.classpath,"com.lightchat.app.data.db.MemoryToolSqlProbe"],
        stdin=subprocess.PIPE,stdout=subprocess.PIPE,text=True,encoding="utf-8")
    try:
        suite=unittest.defaultTestLoader.loadTestsFromTestCase(MemoryToolSqlContract)
        result=unittest.TextTestRunner(verbosity=2).run(suite)
    finally:
        PROC.stdin.write('{"op":"quit"}\n'); PROC.stdin.flush()
        PROC.wait(timeout=10)
    raise SystemExit(not result.wasSuccessful())
