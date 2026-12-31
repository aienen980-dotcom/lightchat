#!/usr/bin/env python3
"""Real host SQLite DDL/SQL transaction fault evidence, not Android SQLite runtime.

Input JSON is emitted by OrdinaryTurnSqlProbe from the actual Kotlin
LightChatSchema and OrdinaryTurnSql. All fixtures are synthetic. The appender
marker is a no-op for the default-OFF journal; the explicit fault case raises
there to check rollback of the enclosing transaction, not journal behavior.
"""
import json
import sqlite3
import sys
import unittest

if len(sys.argv) != 2:
    raise SystemExit("usage: verify_ordinary_turn_sql.py <Kotlin probe JSON>")
with open(sys.argv.pop(1), encoding="utf-8") as f:
    PAYLOAD = json.load(f)

class TurnConflict(Exception):
    pass

class InjectedAppenderFailure(Exception):
    pass

def execute_batches(db, batches, fail_appender=False):
    for batch in batches:
        db.execute("BEGIN IMMEDIATE")
        try:
            for step in batch:
                kind = step["kind"]
                if kind == "APPEND_ORDINARY_USER":
                    if fail_appender:
                        raise InjectedAppenderFailure("fixture appender failure before successful commit")
                    continue  # actual default-OFF appender is deliberately not under test here
                cur = db.execute(step["sql"], step["args"])
                wanted = step["expectedRows"]
                if kind == "CHECK":
                    got = cur.fetchone()[0]
                else:
                    got = cur.rowcount
                if wanted is not None and got != wanted:
                    raise TurnConflict(step["label"])
            db.commit()
        except Exception:
            db.rollback()
            raise

def rows(db, table):
    return db.execute("SELECT * FROM " + table + " ORDER BY id").fetchall()

def snapshot(db):
    return tuple(tuple(rows(db,t)) for t in ("conversations","message_nodes","attachments"))

class OrdinaryTurnSqlContract(unittest.TestCase):
    def db(self,name):
        db=sqlite3.connect(":memory:",isolation_level=None)
        self.addCleanup(db.close)
        db.execute("PRAGMA foreign_keys=ON")
        self.assertEqual(1,db.execute("PRAGMA foreign_keys").fetchone()[0])
        for ddl in PAYLOAD["ddl"]:
            db.execute(ddl)
        scenario=PAYLOAD[name]
        execute_batches(db,[scenario["seed"]])
        self.assertEqual([],db.execute("PRAGMA foreign_key_check").fetchall())
        return db,scenario["batches"]

    def leaf(self,db,c):
        row=db.execute("SELECT active_leaf_id FROM conversations WHERE id=?",(c,)).fetchone()
        return None if row is None else row[0]

    def message(self,db,id):
        return db.execute("SELECT conversation_id,parent_id,role,status,attachment_ids,content FROM message_nodes WHERE id=?",(id,)).fetchone()

    def fault(self,name,ddl):
        db,batches=self.db(name)
        before=snapshot(db)
        db.execute(ddl)
        with self.assertRaises(sqlite3.DatabaseError):
            execute_batches(db,batches)
        self.assertEqual(before,snapshot(db),"all original rows and leaf must survive rollback unchanged")
        self.assertEqual([],db.execute("PRAGMA foreign_key_check").fetchall())

    def message_fault(self,name,id):
        self.fault(name,"CREATE TRIGGER fail_message BEFORE INSERT ON message_nodes "
            "WHEN NEW.id='"+id+"' BEGIN SELECT RAISE(ABORT,'fixture message failure'); END")

    def leaf_fault(self,name):
        self.fault(name,"CREATE TRIGGER fail_leaf BEFORE UPDATE OF active_leaf_id ON conversations "
            "WHEN NEW.active_leaf_id='new-a' BEGIN SELECT RAISE(ABORT,'fixture leaf failure'); END")

    def test_new_success_all_rows_and_attachment_metadata(self):
        db,batches=self.db("new");execute_batches(db,batches)
        self.assertEqual(1,len(rows(db,"conversations")))
        self.assertEqual(2,len(rows(db,"message_nodes")))
        self.assertEqual(2,len(rows(db,"attachments")))
        self.assertEqual("new-a",self.leaf(db,"new-c"))
        u=self.message(db,"new-u");a=self.message(db,"new-a")
        self.assertEqual(("new-c",None,"USER","COMPLETED"),u[:4])
        self.assertEqual(["att-a","att-b"],json.loads(u[4]))
        self.assertEqual(("new-c","new-u","ASSISTANT","PENDING"),a[:4])
        self.assertEqual([("att-a","new-c","new-u","private-att-a"),("att-b","new-c","new-u","private-att-b")],
            db.execute("SELECT id,conversation_id,message_id,local_path FROM attachments ORDER BY id").fetchall())
        self.assertEqual([],db.execute("PRAGMA foreign_key_check").fetchall())

    def test_existing_success_keeps_original_branches(self):
        db,batches=self.db("existing");execute_batches(db,batches)
        self.assertEqual("new-a",self.leaf(db,"existing-c"))
        self.assertEqual(("existing-c","old-a","USER","COMPLETED"),self.message(db,"new-u")[:4])
        self.assertEqual("old-u",self.message(db,"other-a")[1])
        self.assertEqual(5,len(rows(db,"message_nodes")))

    def test_edit_success_retains_shared_private_file_and_original_branch(self):
        db,batches=self.db("edit");execute_batches(db,batches)
        self.assertEqual("new-a",self.leaf(db,"edit-c"))
        self.assertEqual(None,self.message(db,"new-u")[1])
        self.assertEqual("old-u",self.message(db,"old-a")[1])
        self.assertEqual([("new-att","new-u","shared-private"),("old-att","old-u","shared-private")],
            db.execute("SELECT id,message_id,local_path FROM attachments ORDER BY id").fetchall())

    def test_regenerate_success_does_not_create_second_user_or_attachment(self):
        db,batches=self.db("regen");execute_batches(db,batches)
        self.assertEqual("new-a",self.leaf(db,"regen-c"))
        self.assertEqual("old-u",self.message(db,"new-a")[1])
        self.assertEqual(3,len(rows(db,"message_nodes")))
        self.assertEqual([],rows(db,"attachments"))

    def test_existing_null_leaf_success(self):
        db,batches=self.db("existingEmpty");execute_batches(db,batches)
        self.assertEqual("new-a",self.leaf(db,"existing-c"))
        self.assertEqual(None,self.message(db,"new-u")[1])
        self.assertEqual(2,len(rows(db,"message_nodes")))

    def test_new_conversation_insert_failure_is_clean(self):
        self.fault("new","CREATE TRIGGER fail_create BEFORE INSERT ON conversations BEGIN SELECT RAISE(ABORT,'fixture create'); END")

    def test_duplicate_transaction_ids_do_not_mutate_already_committed_rows(self):
        db,batches=self.db("new");execute_batches(db,batches);before=snapshot(db)
        with self.assertRaises(sqlite3.DatabaseError):
            execute_batches(db,batches)
        self.assertEqual(before,snapshot(db))

    def test_new_user_insert_failure_rolls_back_created_conversation(self):
        self.message_fault("new","new-u")

    def test_new_second_attachment_failure_rolls_back_conversation_and_first_attachment(self):
        self.fault("new","CREATE TRIGGER fail_att BEFORE INSERT ON attachments WHEN NEW.id='att-b' BEGIN SELECT RAISE(ABORT,'fixture attachment'); END")

    def test_new_assistant_failure_rolls_back_user_attachments_and_conversation(self):
        self.message_fault("new","new-a")

    def test_new_leaf_failure_rolls_back_all_inserted_rows(self):
        self.leaf_fault("new")

    def test_existing_assistant_failure_does_not_commit_user_or_attachment(self):
        self.message_fault("existing","new-a")

    def test_existing_leaf_failure_does_not_commit_user_or_reply(self):
        self.leaf_fault("existing")

    def test_edit_assistant_failure_preserves_original_branch_and_file_references(self):
        self.message_fault("edit","new-a")

    def test_regenerate_leaf_failure_does_not_leave_orphan_assistant(self):
        self.leaf_fault("regen")

    def test_stale_existing_leaf_must_refuse_and_preserve_newer_branch(self):
        db,batches=self.db("existing")
        db.execute("UPDATE conversations SET active_leaf_id='other-a' WHERE id='existing-c'")
        before=snapshot(db)
        with self.assertRaises(TurnConflict):
            execute_batches(db,batches)
        self.assertEqual(before,snapshot(db))
        self.assertEqual("other-a",self.leaf(db,"existing-c"))

    def test_stale_edit_source_revision_must_refuse(self):
        db,batches=self.db("edit")
        db.execute("UPDATE message_nodes SET content='changed elsewhere',updated_at=99 WHERE id='old-u'")
        before=snapshot(db)
        with self.assertRaises(TurnConflict):
            execute_batches(db,batches)
        self.assertEqual(before,snapshot(db))

    def test_cross_conversation_source_attachment_must_refuse(self):
        db,batches=self.db("edit")
        # Legacy FK columns are independently valid; explicit owner check is needed.
        db.execute("UPDATE attachments SET conversation_id='other-c' WHERE id='old-att'")
        before=snapshot(db)
        self.assertEqual([],db.execute("PRAGMA foreign_key_check").fetchall())
        with self.assertRaises(TurnConflict):
            execute_batches(db,batches)
        self.assertEqual(before,snapshot(db))

    def test_fault_at_ordinary_user_appender_boundary_rolls_back_complete_turn(self):
        db,batches=self.db("textOnly");before=snapshot(db)
        with self.assertRaises(InjectedAppenderFailure):
            execute_batches(db,batches,fail_appender=True)
        self.assertEqual(before,snapshot(db))

if __name__ == "__main__":
    unittest.main(verbosity=2)
