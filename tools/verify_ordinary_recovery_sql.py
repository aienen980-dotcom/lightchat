#!/usr/bin/env python3
"""Same host SQLite regression with actual emitted schema + old/production SQL.
Never touches user data; every fixture is synthetic in-memory SQLite.
"""
import base64
import sqlite3
import sys
import unittest

MODE=sys.argv.pop(1)
path=sys.argv.pop(1)
lines=[base64.b64decode(line.strip()).decode("utf-8") for line in open(path,encoding="ascii") if line.strip()]
split=lines.index("SQL_START")
schema=lines[:split]
sql=lines[split+1]

def db_new():
    db=sqlite3.connect(":memory:", isolation_level=None)
    db.execute("PRAGMA foreign_keys=ON")
    for s in schema: db.execute(s)
    for c in ("a","b"):
        db.execute("INSERT INTO conversations(id,title,created_at,updated_at,active_leaf_id) VALUES (?,?,1,2,?)",(c,c,"answer-"+c))
        db.execute("INSERT INTO message_nodes(id,conversation_id,parent_id,role,content,status,created_at,updated_at) VALUES (?,?,NULL,'USER','u','COMPLETED',1,2)",("user-"+c,c))
        db.execute("""INSERT INTO message_nodes(id,conversation_id,parent_id,role,content,reasoning_content,usage_json,finish_reason,status,created_at,updated_at,error_info)
            VALUES (?,?,?,'ASSISTANT','partial answer','partial reasoning','{"totalTokens":7}','length','STREAMING',3,10,'earlier detail')""",
            ("answer-"+c,c,"user-"+c))
    return db

def recover(db,id="answer-a",conversation="a",parent="user-a",now=20):
    if MODE=="legacy": return db.execute(sql,("INTERRUPTED",now,"PENDING","STREAMING")).rowcount
    return db.execute(sql,(now,"local recovery",id,conversation,parent)).rowcount

def value(db,id="answer-a"):
    return db.execute("SELECT status,content,reasoning_content,usage_json,finish_reason,updated_at,error_info FROM message_nodes WHERE id=?",(id,)).fetchone()

class RecoverySqlContract(unittest.TestCase):
    def fresh(self):
        db=db_new(); self.addCleanup(db.close); return db
    def test_only_exact_owner_loses_live_status_other_running_owner_preserved(self):
        db=self.fresh()
        before=value(db,"answer-b")
        self.assertEqual(1,recover(db))
        self.assertEqual("INTERRUPTED",value(db)[0]);self.assertEqual(before,value(db,"answer-b"))
        self.assertEqual("answer-a",db.execute("SELECT active_leaf_id FROM conversations WHERE id='a'").fetchone()[0])
    def test_wrong_conversation_or_parent_cannot_interrupt(self):
        for c,p in [("b","user-a"),("a","user-b")]:
            db=self.fresh(); before=value(db)
            self.assertEqual(0,recover(db,conversation=c,parent=p));self.assertEqual(before,value(db))
    def test_preserves_partial_usage_prior_error_and_monotone_timestamp(self):
        db=self.fresh(); before=value(db)
        recover(db,now=5); after=value(db)
        self.assertEqual("INTERRUPTED",after[0]);self.assertEqual(before[1:5],after[1:5])
        self.assertEqual(10,after[5]);self.assertEqual(before[6],after[6])
    def test_terminal_and_absent_id_are_noops(self):
        db=self.fresh();db.execute("UPDATE message_nodes SET status='COMPLETED' WHERE id='answer-a'")
        before=value(db);other=value(db,"answer-b")
        self.assertEqual(0,recover(db));self.assertEqual(before,value(db))
        self.assertEqual(0,recover(db,id="missing"));self.assertEqual(other,value(db,"answer-b"))
        self.assertEqual(4,db.execute("SELECT count(*) FROM message_nodes").fetchone()[0])
    def test_rolled_back_repair_never_claims_terminal(self):
        db=self.fresh(); before=value(db)
        db.execute("BEGIN");recover(db);db.execute("ROLLBACK")
        self.assertEqual(before,value(db))

if __name__=="__main__": unittest.main(verbosity=2)
