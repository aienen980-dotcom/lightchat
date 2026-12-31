#!/usr/bin/env python3
"""Host SQLite verification of production MemoryPageQuery SQL; synthetic fixture, not Android profiling.

Run after compiling app/src/test/.../MemoryPageSqlProbe.kt and its production
dependencies. Pass the resulting JVM classes and dependencies as a classpath:
  python3 tools/verify_memory_page_sql.py --classpath '<classes>:<runtime jars>'
"""
import argparse
import base64
import sqlite3
import subprocess


def enc(value):
    return base64.b64encode(value.encode("utf-8")).decode("ascii")


def dec(value):
    return base64.b64decode(value).decode("utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--classpath", required=True)
    parser.add_argument("--java", default="java")
    args = parser.parse_args()
    proc = subprocess.Popen(
        [args.java, "-cp", args.classpath, "com.lightchat.app.data.db.MemoryPageSqlProbe"],
        stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, encoding="utf-8",
    )

    def command(*fields):
        proc.stdin.write("\t".join(fields) + "\n")
        proc.stdin.flush()
        response = proc.stdout.readline()
        if not response:
            raise RuntimeError("Kotlin SQL probe terminated")
        return [dec(part) for part in response.rstrip("\n").split("\t")]

    db = sqlite3.connect(":memory:")
    db.row_factory = sqlite3.Row
    try:
        for ddl in command("SCHEMA"):
            db.execute(ddl)
        scopes = ["GLOBAL", "ASSISTANT", "CONVERSATION"]
        categories = ["FACT", "PREFERENCE", "PROJECT", "EVENT", "INSTRUCTION", "OTHER"]
        statuses = ["ACTIVE", "ARCHIVED", "SUPERSEDED", "PENDING_REVIEW"]
        fixture = []
        source_fixture = []
        for i in range(10_000):
            item_id = f"m{i:05d}"
            content = f"note {i}"
            if i == 1234:
                content = "literal %_x' or 1=1 --"
            elif i == 2345:
                content = "literal abx' or 1=1 --"
            elif i == 3465:
                content = "preference marker in body"
            elif i == 4570:
                content = "中文会话标记"
            fixture.append({
                "id": item_id,
                "scope_type": scopes[i % len(scopes)],
                "scope_id": "" if i % len(scopes) == 0 else f"scope{i % 17}",
                "category": categories[(i // 7) % len(categories)],
                "content": content,
                "normalized_content": content.lower(),
                "created_at": i,
                "updated_at": i // 5,  # deliberate equal timestamps across IDs
                "status": statuses[(i // 3) % len(statuses)],
                "pinned": int(i % 7 == 0),
            })
            source_fixture.append((item_id, f"c{i % 17}", f"s{i:05}"))
            if i % 13 == 0:
                source_fixture.append((item_id, "other", ""))
        columns = list(fixture[0])
        db.executemany(
            "INSERT INTO memories (" + ", ".join(columns) + ") VALUES (" + ", ".join("?" for _ in columns) + ")",
            [tuple(row[c] for c in columns) for row in fixture],
        )
        db.executemany("INSERT INTO memory_sources(memory_id,conversation_id,message_id) VALUES(?,?,?)", source_fixture)

        def statement(order="RECENT", query="", scope="-", status="-", lang="en", size=50, cursor=None):
            tail = ("-", "", "") if cursor is None else (str(cursor["pinned"]), str(cursor["updated_at"]), enc(cursor["id"]))
            sql, *bound = command("MEMORY", order, enc(query), scope, status, lang, str(size), *tail)
            return sql, bound

        def scan(order="RECENT", query="", scope="-", status="-", lang="en", size=50):
            result = []
            cursor = None
            seen = set()
            pages = 0
            while True:
                sql, bound = statement(order, query, scope, status, lang, size, cursor)
                page = db.execute(sql, bound).fetchall()
                assert len(page) <= size + 1, (size, len(page))
                shown = page[:size]
                for row in shown:
                    assert row["id"] not in seen, f"duplicate id: {row['id']}"
                    seen.add(row["id"])
                result.extend(shown)
                pages += 1
                if len(page) <= size:
                    break
                assert shown, "non-advancing keyset page"
                cursor = shown[-1]
                assert pages <= (len(fixture) // size) + 2, "unbounded page traversal"
            return result, pages

        def expected(predicate, order):
            return sorted(
                (row for row in fixture if predicate(row)),
                key=lambda row: (-row["pinned"], -row["updated_at"] if order == "RECENT" else row["updated_at"], row["id"]),
            )

        def check(label, predicate, **kwargs):
            rows, pages = scan(**kwargs)
            want = expected(predicate, kwargs.get("order", "RECENT"))
            assert [r["id"] for r in rows] == [r["id"] for r in want], label
            print(f"PASS {label}: {len(rows)} records across {pages} bounded page(s)")
            return rows

        recent = check("all 10k newest-first/pinned/id ties", lambda r: True)
        check("all 10k oldest-first/pinned/id ties", lambda r: True, order="OLDEST")
        check("scope/status conjunction", lambda r: r["scope_type"] == "ASSISTANT" and r["status"] == "ARCHIVED",
              scope="ASSISTANT", status="ARCHIVED", size=17)
        check("literal % _ and quoted SQL-like input", lambda r: "%_x' or 1=1 --" in r["normalized_content"],
              query="%_x' OR 1=1 --")
        check("English category label or body", lambda r: r["category"] == "PREFERENCE" or "preference" in r["normalized_content"],
              query=" Preference ")
        check("Chinese scope label or body intersected with status", lambda r: r["status"] == "PENDING_REVIEW" and
              (r["scope_type"] == "CONVERSATION" or "会话" in r["normalized_content"]),
              query=" 会话 ", status="PENDING_REVIEW", lang="zh")
        check("Chinese category label", lambda r: r["category"] == "PREFERENCE", query="偏好", lang="zh")
        check("empty results", lambda r: False, query="does-not-exist")

        ids = [row["id"] for row in recent[:50]]
        source_sql, *source_args = command("SOURCE", *(enc(i) for i in ids))
        returned = [tuple(row) for row in db.execute(source_sql, source_args)]
        assert returned == sorted(source for source in source_fixture if source[0] in ids)
        assert set(source_args) == set(ids)
        print(f"PASS source query: {len(returned)} source rows only for {len(ids)} current-page memory IDs")

        sql, bound = statement()
        print("Host SQLite EXPLAIN QUERY PLAN (first page; not a device benchmark):")
        for row in db.execute("EXPLAIN QUERY PLAN " + sql, bound):
            print(tuple(row))
        print("PASS host SQLite checks; synthetic 10k fixture; Android query cancellation/UI not covered")
    finally:
        db.close()
        if proc.poll() is None:
            proc.stdin.write("QUIT\n")
            proc.stdin.flush()
        proc.wait(timeout=10)


if __name__ == "__main__":
    main()
