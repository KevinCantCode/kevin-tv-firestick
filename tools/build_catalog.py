#!/usr/bin/env python3
"""Convert the Kevin TV web catalog (catalog.json.gz) into the SQLite database the
Fire TV app ships with.  The stick has 1 GB of RAM, so the app queries this file
instead of holding the 50 MB catalog in memory.

Usage: python3 build_catalog.py <catalog.json.gz> <out.db>

The orderings below mirror app/server.py in the web app (Catalog.load, genre_order,
live_group_order) so both apps show the same things in the same order.
"""
import gzip, json, os, re, sqlite3, sys

FILLER_GROUPS = {"DramaBite", "Tabii", "Turkish", "Multi Sub", "Biblical"}
MOVIE_ROWS = ["New Releases", "Action", "Comedy", "Thriller", "Horror", "Sci-Fi", "Crime", "Romance",
              "Animation", "Kids", "Documentary", "Classic", "Christmas", "Sports", "4K"]
SHOW_ROWS = ["Drama", "Crime", "Comedy", "Sci-Fi", "Action", "Mystery", "Reality", "Animation", "Anime",
             "Documentary", "Family", "Western", "War", "4K"]
LIVE_ORDER = ["EN | Sports", "EN | News", "EN | Entertainment", "EN | Cinema", "EN | Kids", "EN | Documentary",
              "EN | Music", "EN | 4K", "EN | Events", "EN | Local", "EN | Timeshift", "EN | Other"]


def norm(s):
    s = (s or "").lower()
    s = re.sub(r"[^a-z0-9一-鿿 ]+", " ", s)
    return re.sub(r"\s+", " ", s).strip()


def genre_order(g):
    pri = {x: i for i, x in enumerate(MOVIE_ROWS + SHOW_ROWS)}
    if g.isdigit():
        return (2, -int(g))
    return (0 if g in pri else 1, pri.get(g, 99), g)


def live_group_order(g):
    return (LIVE_ORDER.index(g) if g in LIVE_ORDER else 50 + (10 if g.startswith("CN") else 0), g)


def season_num(k):
    return int(k) if k.isdigit() else 0


def main(src, out):
    with gzip.open(src, "rb") as f:
        d = json.loads(f.read().decode("utf-8"))
    movies, shows, live = d.get("movies", []), d.get("shows", []), d.get("live", [])
    if os.path.exists(out):
        os.remove(out)
    db = sqlite3.connect(out)
    db.executescript("""
    PRAGMA page_size=4096; PRAGMA journal_mode=OFF; PRAGMA synchronous=OFF;
    CREATE TABLE meta(k TEXT PRIMARY KEY, v TEXT);
    CREATE TABLE movies(id TEXT PRIMARY KEY, ord INTEGER, t TEXT, tl TEXT, y INTEGER, p TEXT, g TEXT,
                        r REAL, a INTEGER, x TEXT, tm TEXT, top INTEGER, q TEXT);
    CREATE TABLE shows(id TEXT PRIMARY KEY, ord INTEGER, t TEXT, tl TEXT, y INTEGER, c TEXT, b TEXT, pl TEXT,
                       g TEXT, gr TEXT, cast_ TEXT, r REAL, lm INTEGER, ne INTEGER, ns INTEGER, top INTEGER, q TEXT);
    CREATE TABLE episodes(id TEXT PRIMARY KEY, show_id TEXT, season TEXT, flat INTEGER, n INTEGER, t TEXT,
                          x TEXT, p TEXT, d INTEGER, pl TEXT);
    CREATE TABLE live(id TEXT PRIMARY KEY, ord INTEGER, n TEXT, l TEXT, g TEXT, e TEXT, x TEXT, q TEXT);
    """)

    # ---- movies ("top" = rank in the Top Rated list, same filter as the web app)
    top = sorted([m for m in movies if m.get("p") and m.get("tm") and (m.get("y") or 0) >= 1970
                  and 7.0 <= (m.get("r") or 0) < 9.0 and m["g"] not in FILLER_GROUPS],
                 key=lambda m: (-round(m.get("r") or 0), -(m.get("a") or 0)))
    toprank = {m["id"]: i for i, m in enumerate(top)}
    db.executemany("INSERT INTO movies VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)", [
        (m["id"], i, m["t"], m["t"].lower(), m.get("y"), m.get("p") or None, m["g"], m.get("r"), m.get("a") or 0,
         m.get("x"), m.get("tm") or None, toprank.get(m["id"]), norm(m["t"])) for i, m in enumerate(movies)])

    # ---- shows + episodes ("flat" = position in the whole-show running order, for next-episode)
    stop = sorted([s for s in shows if s.get("c") and s.get("pl") and s.get("ne", 0) >= 6
                   and 7.5 <= (s.get("r") or 0) < 9.5 and s["g"] not in FILLER_GROUPS],
                  key=lambda s: (-round(s.get("r") or 0, 1), -(s.get("lm") or 0)))
    stoprank = {s["id"]: i for i, s in enumerate(stop)}
    eprows = []
    for i, s in enumerate(shows):
        db.execute("INSERT INTO shows VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                   (s["id"], i, s["t"], s["t"].lower(), s.get("y"), s.get("c") or None, s.get("b") or None,
                    s.get("pl") or None, s["g"], s.get("gr") or None, s.get("cast") or None, s.get("r"),
                    s.get("lm") or 0, s.get("ne") or 0, len(s["seasons"]), stoprank.get(s["id"]), norm(s["t"])))
        flat = 0
        for sn in sorted(s["seasons"], key=season_num):
            for e in s["seasons"][sn]:
                eprows.append((e[0], s["id"], sn, flat, e[1], e[2], e[3], e[4] or None, e[5], e[6] or None))
                flat += 1
    db.executemany("INSERT INTO episodes VALUES(?,?,?,?,?,?,?,?,?,?)", eprows)

    db.executemany("INSERT INTO live VALUES(?,?,?,?,?,?,?,?)", [
        (c["id"], i, c["n"], c.get("l") or None, c["g"], c.get("e") or None, c.get("x") or "ts", norm(c["n"]))
        for i, c in enumerate(live)])

    db.executescript("""
    CREATE INDEX movies_g ON movies(g, a DESC, ord);
    CREATE INDEX movies_a ON movies(a DESC, ord);
    CREATE INDEX movies_top ON movies(top) WHERE top IS NOT NULL;
    CREATE INDEX shows_g ON shows(g, lm DESC, ord);
    CREATE INDEX shows_lm ON shows(lm DESC, ord);
    CREATE INDEX shows_top ON shows(top) WHERE top IS NOT NULL;
    CREATE INDEX episodes_show ON episodes(show_id, flat);
    CREATE INDEX live_g ON live(g, ord);
    """)

    def counts(items):
        c = {}
        for x in items:
            c[x["g"]] = c.get(x["g"], 0) + 1
        return c
    mg, sg, lg = counts(movies), counts(shows), counts(live)
    meta = {
        "counts": json.dumps(d.get("counts")),
        "generated": json.dumps(d.get("generated")),
        "movie_genres": json.dumps([{"g": g, "n": mg[g]} for g in sorted(mg, key=genre_order)]),
        "show_genres": json.dumps([{"g": g, "n": sg[g]} for g in sorted(sg, key=genre_order)]),
        "live_groups": json.dumps([{"g": g, "n": lg[g]} for g in sorted(lg, key=live_group_order)]),
    }
    db.executemany("INSERT INTO meta VALUES(?,?)", meta.items())
    db.commit()
    db.execute("VACUUM")
    db.close()
    print(f"catalog.db: {len(live)} live, {len(movies)} movies, {len(shows)} shows, {len(eprows)} episodes, "
          f"{os.path.getsize(out) / 1e6:.1f} MB")


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
