#!/usr/bin/env python3
"""Execute production MemoryRetrievalQuery SQL on a synthetic host SQLite fixture.

Run with compiled MemoryRetrievalSqlProbe JVM classes and exact dependencies.
This is not an Android/device test or latency benchmark.
"""
import argparse
import json
import sqlite3
import subprocess


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--classpath", required=True)
    parser.add_argument("--java", default="java")
    args = parser.parse_args()
    proc = subprocess.Popen(
        [args.java, "-cp", args.classpath, "com.lightchat.app.data.db.MemoryRetrievalSqlProbe"],
        stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, encoding="utf-8",
    )

    def probe(op, **fields):
        proc.stdin.write(json.dumps({"op": op, **fields}, ensure_ascii=False) + "\n")
        proc.stdin.flush()
        response = proc.stdout.readline()
        if not response:
            raise RuntimeError("Kotlin retrieval probe stopped")
        return json.loads(response)

    db = sqlite3.connect(":memory:")
    db.row_factory = sqlite3.Row
    try:
        for ddl in probe("schema"):
            db.execute(ddl)
        now = 1000
        scopes = [
            {"type": "GLOBAL", "id": ""},
            {"type": "ASSISTANT", "id": "profile-1"},
            {"type": "CONVERSATION", "id": "conv-1"},
        ]
        hostile_scope = "conv' OR 1=1 --"

        def row(memory_id, content, scope_type="GLOBAL", scope_id="", status="ACTIVE",
                expiry=None, pinned=0, importance=3, time=100):
            return {
                "id": memory_id, "scope_type": scope_type, "scope_id": scope_id,
                "category": "FACT", "content": content, "normalized_content": "",
                "created_at": time, "updated_at": time, "status": status,
                "valid_until": expiry, "pinned": pinned, "importance": importance,
            }

        rows = [
            row("g-hit", " RUST 所有权 ", time=1, importance=5),
            row("g-pinned", "Unrelated pinned fact", pinned=1),
            row("g-miss", "coffee"),
            row("g-equal", "rust", expiry=now),
            row("g-past", "rust", expiry=now - 1),
            row("g-future", "rust", expiry=now + 1),
            row("g-archived", "rust", status="ARCHIVED", pinned=1),
            row("g-pending", "rust", status="PENDING_REVIEW", pinned=1),
            row("c-hit", "所有权", "CONVERSATION", "conv-1"),
            row("c-other", "rust", "CONVERSATION", "conv-2", pinned=1),
            row("a-hit", "RUST", "ASSISTANT", "profile-1"),
            row("a-other", "rust", "ASSISTANT", "profile-2", pinned=1),
            row("bogus-global", "rust", "GLOBAL", "not-global"),
            row("literal-scope", "rust", "CONVERSATION", hostile_scope),
            row("unicode", "Kotlin memory"),
            row("embedded-null", "before\u0000rust after"),
            row("c-pinned", "pinned unrelated conversation", "CONVERSATION", "conv-1", pinned=1),
            row("a-miss", "unrelated assistant", "ASSISTANT", "profile-1"),
        ]
        normalized = probe("normalize", contents=[r["content"] for r in rows])
        assert len(normalized) == len(rows)
        for r, value in zip(rows, normalized):
            r["normalized_content"] = value

        filler = [row(f"filler-{i:05d}", f"irrelevant text {i}", "CONVERSATION", f"other-{i % 500}",
                      pinned=i % 2, time=10000 + i) for i in range(10_000)]
        for r in filler:
            r["normalized_content"] = r["content"]
        fixture = rows + filler
        columns = list(fixture[0])
        db.executemany(
            "INSERT INTO memories (" + ", ".join(columns) + ") VALUES (" + ", ".join("?" for _ in columns) + ")",
            [tuple(r[c] for c in columns) for r in fixture],
        )
        db.executemany("INSERT INTO memory_sources(memory_id,conversation_id,message_id) VALUES(?,?,?)",
                       [(r["id"], f"source-{i}", f"msg-{i}") for i, r in enumerate(fixture)])
        db.commit()

        # Any SQL read of provenance now fails: a candidate query must not touch this table.
        def authorize(action, arg1, arg2, database, trigger):
            return sqlite3.SQLITE_DENY if action == sqlite3.SQLITE_READ and arg1 == "memory_sources" else sqlite3.SQLITE_OK
        db.set_authorizer(authorize)

        def eligible(r, allowed):
            return ((r["scope_type"], r["scope_id"]) in {(s["type"], s["id"]) for s in allowed}
                    and r["status"] == "ACTIVE"
                    and (r["valid_until"] is None or r["valid_until"] > now))

        def run(name, query, allowed, expected_ids):
            statement = probe("query", now=now, query=query, scopes=allowed)
            assert statement is not None, name
            sql, bound = statement["sql"], statement["args"]
            assert "memory_sources" not in sql and " LIMIT " not in sql
            actual = [dict(r) for r in db.execute(sql, bound)]
            actual_ids = {r["id"] for r in actual}
            assert actual_ids == expected_ids, (
                name, f"actual={len(actual_ids)} expected={len(expected_ids)}",
                f"extra sample={sorted(actual_ids - expected_ids)[:12]}",
                f"missing={sorted(expected_ids - actual_ids)[:12]}",
            )
            full_selected = probe("select", now=now, query=query, scopes=allowed, rows=rows)
            filtered_selected = probe("select", now=now, query=query, scopes=allowed, rows=actual)
            assert filtered_selected == full_selected, (name, filtered_selected, full_selected)
            print(f"PASS {name}: {len(actual)} candidates; identical Kotlin selected IDs/order {filtered_selected}")
            return statement

        query = "Rust 所有 Kotlin"
        expected = {"g-hit", "g-pinned", "g-future", "c-hit", "a-hit", "unicode", "embedded-null", "c-pinned"}
        st = run("active exact scopes + expiry + normalized terms incl. pinned, Unicode, embedded NUL",
                 query, scopes, expected)
        run("termless pinned only", "", scopes, {"g-pinned", "c-pinned"})
        run("no keyword match still retains pinned", "unfindablekeyword", scopes, {"g-pinned", "c-pinned"})

        broad = " ".join(f"term{i}" for i in range(65)) + " Rust"
        assert len(probe("terms", query=broad)) > 64
        run("excess terms: scope/status/expiry fallback with no recall loss", broad, scopes,
            {r["id"] for r in rows if eligible(r, scopes)})
        run("literal quoted scope binding", "Rust", [{"type": "CONVERSATION", "id": hostile_scope}], {"literal-scope"})
        assert probe("query", now=now, query=query, scopes=[]) is None
        print("PASS empty scope emits no SQL")
        print(f"Host SQLite EXPLAIN QUERY PLAN: {len(fixture)} synthetic memory rows, equal number of sources (not queried)")
        for explain in db.execute("EXPLAIN QUERY PLAN " + st["sql"], st["args"]):
            print(tuple(explain))
        print("PASS host SQLite retrieval query / ranking parity; no Android-native or latency claims")
    finally:
        db.close()
        if proc.poll() is None:
            proc.stdin.write(json.dumps({"op": "quit"}) + "\n")
            proc.stdin.flush()
        proc.wait(timeout=10)


if __name__ == "__main__":
    main()
