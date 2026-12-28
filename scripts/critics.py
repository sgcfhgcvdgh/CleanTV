"""
Builds app/src/main/assets/critics.json: films and series that professional critics rate highly,
from Wikidata (CC0), which records Rotten Tomatoes (Tomatometer: share of critics' reviews that are
positive) and Metacritic (Metascore: weighted average of critics' scores).

Kept: Tomatometer 90%+ or Metascore 80+. Run by the build workflow; never fails the build, so if
Wikidata is unreachable the previous file (or none) is kept.

Output, compact: [{"t": title, "y": year, "k": "m"|"s", "rt": 97, "mc": 88, "a": [other titles]}]
"""
import json
import os
import re
import sys
import time
import urllib.parse
import urllib.request

OUT = sys.argv[1] if len(sys.argv) > 1 else "app/src/main/assets/critics.json"
ENDPOINT = "https://query.wikidata.org/sparql"
UA = "CleanTV/1.0 (open-source Android TV app; build script)"

QUERY = """
SELECT ?item ?label ?year ?score ?by WHERE {
  VALUES ?type { %s }
  ?item wdt:P31 ?type .
  ?item p:P444 ?st . ?st ps:P444 ?score ; pq:P447 ?by .
  VALUES ?by { wd:Q150248 wd:Q105584 }
  FILTER(regex(?score, "^(9[0-9]|100)%%$|^(8[0-9]|9[0-9]|100)/100$"))
  OPTIONAL { ?item wdt:P577 ?date . }
  OPTIONAL { ?item wdt:P580 ?start . }
  BIND(YEAR(COALESCE(?date, ?start)) AS ?year)
  ?item rdfs:label ?label FILTER(lang(?label) = "en" || lang(?label) = "en-gb")
}
"""

# TV scores are mostly recorded per season: credit each series with its best season.
SEASONS = """
SELECT ?item ?label ?year ?score ?by WHERE {
  ?season wdt:P31 wd:Q3464665 ; wdt:P179 ?item .
  ?season p:P444 ?st . ?st ps:P444 ?score ; pq:P447 ?by .
  VALUES ?by { wd:Q150248 wd:Q105584 }
  FILTER(regex(?score, "^(9[0-9]|100)%$|^(8[0-9]|9[0-9]|100)/100$"))
  OPTIONAL { ?item wdt:P580 ?start . }
  BIND(YEAR(?start) AS ?year)
  ?item rdfs:label ?label FILTER(lang(?label) = "en" || lang(?label) = "en-gb")
}
"""

KINDS = {
    "m": "wd:Q11424",                        # film
    "s": "wd:Q5398426 wd:Q1259759",          # television series, miniseries
}


def run(q):
    url = ENDPOINT + "?" + urllib.parse.urlencode({"query": q, "format": "json"})
    req = urllib.request.Request(url, headers={"User-Agent": UA, "Accept": "application/sparql-results+json"})
    for attempt in range(3):
        try:
            with urllib.request.urlopen(req, timeout=120) as r:
                return json.loads(r.read().decode("utf-8"))["results"]["bindings"]
        except Exception as e:  # noqa: BLE001 - any failure: retry, then give up quietly
            print("wikidata attempt", attempt + 1, "failed:", e)
            # Wikidata may allow only one query a minute: wait it out.
            time.sleep(90)
    return None


def main():
    # The last good file: anything a failed query can't refresh is carried forward from it.
    previous = []
    if os.path.exists(OUT):
        try:
            with open(OUT, encoding="utf-8") as fh:
                previous = json.load(fh)
        except Exception:  # noqa: BLE001
            previous = []
    failed_kinds = set()
    found = {}
    queries = [(k, QUERY % t) for k, t in KINDS.items()] + [("s", SEASONS)]
    for n, (kind, q) in enumerate(queries):
        if n:
            time.sleep(90)  # one query a minute, to stay within Wikidata's limits
        rows = run(q)
        if rows is None:
            print("query for", kind, "failed; carrying those forward from the last file")
            failed_kinds.add(kind)
            continue
        for b in rows:
            item = b["item"]["value"]
            e = found.setdefault(item, {"k": kind, "t": None, "a": set(), "y": None, "rt": None, "mc": None})
            label = b["label"]["value"].strip()
            if e["t"] is None:
                e["t"] = label
            elif label != e["t"]:
                e["a"].add(label)
            y = b.get("year", {}).get("value")
            if y and y.lstrip("-").isdigit():
                y = int(y)
                e["y"] = y if e["y"] is None else min(e["y"], y)
            score = b["score"]["value"]
            by = b["by"]["value"].rsplit("/", 1)[-1]
            m = re.match(r"^(\d+)", score)
            if not m:
                continue
            v = int(m.group(1))
            if by == "Q105584":
                e["rt"] = max(e["rt"] or 0, v)
            else:
                e["mc"] = max(e["mc"] or 0, v)
    out = []
    for e in found.values():
        if not e["t"]:
            continue
        row = {"t": e["t"], "k": e["k"]}
        if e["y"]:
            row["y"] = e["y"]
        if e["rt"]:
            row["rt"] = e["rt"]
        if e["mc"]:
            row["mc"] = e["mc"]
        if e["a"]:
            row["a"] = sorted(e["a"])[:3]
        out.append(row)
    if not found:
        print("Wikidata unreachable; keeping the existing file")
        return
    have = {(r["t"].lower(), r["k"]) for r in out}
    for r in previous:
        if r.get("k") in failed_kinds and (r["t"].lower(), r["k"]) not in have:
            out.append(r)
    out.sort(key=lambda r: (-(max(r.get("rt", 0), r.get("mc", 0))), r["t"]))
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    with open(OUT, "w", encoding="utf-8") as fh:
        json.dump(out, fh, ensure_ascii=False, separators=(",", ":"))
    films = sum(1 for r in out if r["k"] == "m")
    print(f"critics.json: {films} films, {len(out) - films} series, {os.path.getsize(OUT) // 1024} KB")


if __name__ == "__main__":
    try:
        main()
    except Exception as e:  # noqa: BLE001 - the build must never fail because of this
        print("critics.py failed, keeping the existing file:", e)
