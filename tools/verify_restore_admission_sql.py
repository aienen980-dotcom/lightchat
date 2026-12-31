#!/usr/bin/env python3
"""Host SQLite ACTUAL storage; synthetic parameterized rows, in-memory only.
Use with RestoreAdmissionSqlProbe. Not Android SQLiteDatabase or a user backup."""
import base64
import sqlite3
import sys

db = sqlite3.connect(":memory:", isolation_level=None)
db.execute("PRAGMA foreign_keys=ON")
assert db.execute("PRAGMA foreign_keys").fetchone()[0] == 1

def row(*args):
    result = db.execute(*args).fetchone()
    return str(result[0]) if result else "ABSENT"

for line in sys.stdin:
    cmd, *args = line.rstrip("\n").split("\t")
    reply = "OK"
    if cmd == "DDL":
        db.execute(base64.b64decode(args[0]).decode())
    elif cmd == "SEED":
        db.execute("INSERT INTO conversations(id,title,created_at,updated_at) VALUES ('local','local',1,1)")
        db.execute("INSERT INTO message_nodes(id,conversation_id,content,role,status,created_at,updated_at) VALUES ('local-row','local','streaming','ASSISTANT','STREAMING',1,1)")
    elif cmd == "FINAL_OLD":
        assert db.execute("UPDATE message_nodes SET content='old-final',status='CANCELLED' WHERE id='local-row'").rowcount == 1
    elif cmd in ("BEGIN", "COMMIT", "ROLLBACK"):
        db.execute({"BEGIN":"BEGIN IMMEDIATE","COMMIT":"COMMIT","ROLLBACK":"ROLLBACK"}[cmd])
    elif cmd == "CLEAR":
        db.execute("DELETE FROM message_nodes")
        db.execute("DELETE FROM conversations")
    elif cmd == "CONVERSATION":
        db.execute("INSERT INTO conversations(id,title,created_at,updated_at) VALUES (?, ?,1,1)", (args[0],args[0]))
    elif cmd == "IMPORT":
        conversation, msg, status = args
        db.execute("INSERT INTO message_nodes(id,conversation_id,status,content,reasoning_content,usage_json,role,created_at,updated_at) VALUES (?,?,?,'partial','reason',?,'ASSISTANT',1,1)", (msg,conversation,status,'{"outputTokens":7}'))
    elif cmd == "STATUS":
        reply = row("SELECT status FROM message_nodes WHERE id=?", args)
    elif cmd == "CONTENT":
        reply = row("SELECT content FROM message_nodes WHERE id=?", args)
    elif cmd == "ROW":
        reply = "|".join(db.execute("SELECT status,content,reasoning_content,usage_json FROM message_nodes WHERE id=?", args).fetchone())
    elif cmd == "CHECK_FKS":
        assert db.execute("PRAGMA foreign_key_check").fetchall() == []
    else:
        raise ValueError("unexpected fixture command")
    print(reply, flush=True)
