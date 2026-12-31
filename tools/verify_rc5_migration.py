#!/usr/bin/env python3
"""Compare an actual rc4 schema upgraded with emitted v8 SQL to a fresh database.

Input is the JSON output of com.lightchat.app.data.db.MemoryProposalSqlProbe.
The bundled pre-upgrade DDL comes from the original rc4 build, without user data.
"""
import json
import sqlite3
import sys
from contextlib import closing
from pathlib import Path


def schema(db):
    return db.execute(
        "SELECT type,name,tbl_name,sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY type,name"
    ).fetchall()


def run(path):
    candidate = json.loads(Path(path).read_text(encoding="utf-8"))
    old = Path(__file__).resolve().parents[1] / "app/src/test/resources/rc4-schema-v7.json"
    assert candidate["version"] == 8
    with closing(sqlite3.connect(":memory:")) as db, closing(sqlite3.connect(":memory:")) as fresh:
        db.execute("PRAGMA foreign_keys=ON")
        for sql in json.loads(old.read_text(encoding="utf-8")):
            db.execute(sql)
        for sql in candidate["create"]:
            fresh.execute(sql)
        db.execute("INSERT INTO conversations(id,title,created_at,updated_at) VALUES('a','History',1,2)")
        db.execute("""INSERT INTO message_nodes(id,conversation_id,role,content,status,created_at,updated_at)
            VALUES('m','a','USER','Synthetic','COMPLETED',1,1)""")
        db.execute("""INSERT INTO attachments(id,conversation_id,message_id,display_name,mime_type,size_bytes,local_path,created_at)
            VALUES('f','a','m','text','text/plain',1,'synthetic.txt',1)""")
        db.execute("INSERT INTO memory_tombstones(memory_id,content_hash,deleted_at) VALUES('t','old-hash',1)")
        db.commit()
        with db:
            db.execute("BEGIN")
            for sql in candidate["m78"]:
                db.execute(sql)
        assert schema(db) == schema(fresh)
        assert db.execute("SELECT content FROM message_nodes WHERE id='m'").fetchone() == ("Synthetic",)
        assert db.execute("SELECT content_hash FROM memory_tombstones").fetchone() == ("old-hash",)
        assert db.execute("SELECT * FROM memory_deletion_scopes").fetchall() == []
        assert db.execute("PRAGMA integrity_check").fetchone() == ("ok",)
        assert db.execute("PRAGMA foreign_key_check").fetchall() == []
        db.execute("DELETE FROM conversations WHERE id='a'")
        assert db.execute("SELECT * FROM pending_file_deletions").fetchall() == [("synthetic.txt",)]
        db.rollback()
        assert db.execute("SELECT id FROM attachments").fetchall() == [("f",)]
        assert db.execute("SELECT * FROM pending_file_deletions").fetchall() == []
        print("PASS rc4 v7 to v8, fresh schema parity, retained rows, integrity and cascade rollback")


if __name__ == "__main__":
    run(sys.argv[1])
