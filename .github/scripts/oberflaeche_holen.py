#!/usr/bin/env python3
"""KinoLel (Lel 30.12.2026): Oberfläche von kinolel.de beim Bauen ins APK legen (app/src/main/assets/oberflaeche).

Holt die index.html, alles unter /web/, worauf sie verweist, und die Dateien aus marke/oberflaeche-dateien.txt (öffentlich,
ohne Anmeldung). Plugin-Dateien werden nicht mitgeliefert, die legt die App nach dem ersten Start selbst ab.
Fehlt eine Datei der Liste (Jellyfin inzwischen aktualisiert), nur ein Hinweis – die App holt sie dann vom Server.
Fehlt etwas, worauf die index.html verweist, bricht der Bau ab. Liste erneuern: siehe Doku „Schneller Start“.
Aufruf: python3 .github/scripts/oberflaeche_holen.py [server]"""
import concurrent.futures as cf
import hashlib, json, os, re, shutil, sys, time, urllib.error, urllib.parse, urllib.request

SERVER = (sys.argv[1] if len(sys.argv) > 1 else "https://kinolel.de").rstrip("/")
WURZEL = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
ZIEL = os.path.join(WURZEL, "app/src/main/assets/oberflaeche")
LISTE = os.path.join(WURZEL, "marke/oberflaeche-dateien.txt")
START = "/web/index.html"


def holen(schluessel):
    for versuch in range(4):
        try:
            with urllib.request.urlopen(urllib.request.Request(SERVER + schluessel, headers={"User-Agent": "KinoLel-Build"}), timeout=60) as r:
                return r.read(), r.headers.get_content_type(), r.headers.get("ETag")
        except urllib.error.HTTPError as e:
            if e.code == 404:
                return None
            fehler = e
        except OSError as e:
            fehler = e
        time.sleep(3 * (versuch + 1))
    raise SystemExit(f"{schluessel}: {fehler}")


seite = holen(START)
text = seite[0].decode()
if "main.jellyfin.bundle.js" not in text or "kinolel-lade" not in text:
    raise SystemExit("index.html ist nicht die KinoLel-Startseite")
pflicht = set()
for v in re.findall(r'(?:src|href)="([^"]+)"', text):
    v = v.replace("&amp;", "&")
    if v.startswith("data:") or "/pwa/" in v:
        continue
    u = urllib.parse.urlsplit(urllib.parse.urljoin(SERVER + START, v))
    if u.netloc == urllib.parse.urlsplit(SERVER).netloc and u.path.startswith("/web/"):
        pflicht.add(u.path + (f"?{u.query}" if u.query else ""))
ohne_frage = {p.split("?")[0] for p in pflicht}
liste = [z.strip() for z in open(LISTE, encoding="utf-8") if z.strip() and not z.startswith("#")]
wunsch = {z for z in liste if z not in ohne_frage}

shutil.rmtree(ZIEL, ignore_errors=True)
os.makedirs(ZIEL)
verzeichnis, fehlt, summe = {}, [], 0
with cf.ThreadPoolExecutor(6) as pool:
    for s, a in zip(sorted(pflicht | wunsch), pool.map(holen, sorted(pflicht | wunsch))):
        falsch = a is None or (a[1] == "text/html")
        if falsch and s in pflicht:
            raise SystemExit(f"{s} fehlt auf dem Server, die Startseite verweist aber darauf")
        if falsch:
            fehlt.append(s)
            continue
        name = hashlib.sha1(s.encode()).hexdigest()[:20] + os.path.splitext(s.split("?")[0])[1]
        with open(os.path.join(ZIEL, name), "wb") as f:
            f.write(a[0])
        verzeichnis[s] = {"d": name, "t": a[1], "e": a[2]}
        summe += len(a[0])
with open(os.path.join(ZIEL, "start.html"), "wb") as f:
    f.write(seite[0])
verzeichnis[START] = {"d": "start.html", "t": "text/html", "e": None}
with open(os.path.join(ZIEL, "verzeichnis.json"), "w", encoding="utf-8") as f:
    json.dump(verzeichnis, f, ensure_ascii=False, indent=0, sort_keys=True)
print(f"Oberfläche: {len(verzeichnis)} Dateien, {summe // 1024} KB")
if fehlt:
    print(f"::warning::{len(fehlt)} Dateien der Liste gibt es nicht mehr (Jellyfin aktualisiert?) – marke/oberflaeche-dateien.txt erneuern")
if len(fehlt) > len(wunsch) // 2:
    raise SystemExit("Mehr als die Hälfte der Liste fehlt – bitte erneuern")
