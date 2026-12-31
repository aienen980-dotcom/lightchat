#!/usr/bin/env python3
"""Actual host SQLite driver for MemoryProposalConsentProbe; in-memory fixture only.
Accepts synthetic SQL/bindings from the freeze-tested Kotlin probe over stdin."""
import json
import sqlite3
import sys

db=sqlite3.connect(":memory:",isolation_level=None)
db.execute("PRAGMA foreign_keys=ON")
for line in sys.stdin:
    request=json.loads(line)
    cursor=db.execute(request["sql"],request.get("args",[]))
    result=cursor.fetchone()[0] if request.get("scalar",False) else cursor.rowcount
    print(json.dumps(result),flush=True)
