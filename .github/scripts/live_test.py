#!/usr/bin/env python3
"""KinoLel-Android: Live-TV im eigenen Player der App (Lel 01./02.01.2027: „links neben der Wiedergabezeile einen Live-Knopf …
wenn ich zurückspule, soll eine negative Zahl -1:23 da stehen, ansonsten keine“). Meldet sich mit dem Hilfskonto an und wieder ab.

 1. Sender einschalten: Leiste zeigt „Live“, keine Zeiten wie „00:58“ und „01:06“, Titel ohne Kanalnummer
 2. Zurückspulen (Doppeltipp und Ziehen am Balken) -> Abstand „-0:10“; Tipp auf „Live“ -> wieder live, ohne Zahl
 3. „Programm“: Sender mit laufender Sendung, Zurück schließt nur die Übersicht, Tipp wechselt den Sender
 4. Qualität: Auflösungen statt Mbit, Wechsel von 432p auf 720p kommt an
 5. Film: normale Leiste mit Zeiten, Vorschaubild beim Ziehen (Lel 02.01.2027)
Aufruf: python3 live_test.py <ausgabe-ordner>   (braucht tesseract und Pillow)"""
import csv
import io
import os
import sys

from PIL import Image, ImageChops, ImageOps, ImageStat

HIER = os.path.dirname(os.path.abspath(__file__))
exec(open(os.path.join(HIER, 'applink_test.py'), encoding='utf-8').read().split('\ndef loeschhinweis_test')[0])
START = f'{PAKET}/org.jellyfin.mobile.MainActivity'
DICHTE = 1.75
LAEUFT = ("(async()=>{const a=ApiClient;const s=(await a.getSessions({deviceId:a.deviceId()}))||[];"
          "const x=s.find(v=>v.DeviceId===a.deviceId());return x&&x.NowPlayingItem?x.NowPlayingItem.Name:null})()")


class Seite:
    """Verbindung zur Weboberfläche, die sich bei einem Abbruch (Emulator unter Last) neu verbindet"""

    def __init__(self):
        self.cdp = cdp_verbinden()

    def js(self, code):
        for versuch in range(3):
            try:
                return self.cdp.js(code)
            except Exception as e:  # noqa: BLE001
                print('Verbindung neu:', type(e).__name__, flush=True)
                time.sleep(2)
                self.cdp = cdp_verbinden(60) or self.cdp
        return None

    def rufe(self, methode, **params):
        return self.cdp.rufe(methode, **params)


def anmelden(cdp):
    for _ in range(3):
        if anmeldefelder_fuellen(cdp, BENUTZER, PW):
            time.sleep(0.5)
            cdp.js("document.querySelector('#loginPage .manualLoginForm button[type=submit]').click();true")
            if warten(cdp, "/#\\/home/.test(location.hash)&&!!document.querySelector('.homeSectionsContainer .card')", 60):
                return True
        time.sleep(3)
    anmeldefelder_leeren(cdp)
    return False


def warte(bedingung, frist):
    ende = time.time() + frist
    while time.time() < ende:
        if bedingung():
            return True
        time.sleep(1)
    return False


def foto(name):
    bild(name)
    return Image.open(os.path.join(AUS, name + '.png')).convert('RGB')


def worte(b, kasten, hell=True):
    """Texterkennung in einem Ausschnitt (Anteile links, oben, rechts, unten): [(Wort, x, y)] in Bildpunkten"""
    w, h = b.size
    k = (int(kasten[0] * w), int(kasten[1] * h), int(kasten[2] * w), int(kasten[3] * h))
    teil = ImageOps.grayscale(b.crop(k)).resize(((k[2] - k[0]) * 3, (k[3] - k[1]) * 3))
    if hell:  # weiße Schrift vor Bild: alles nicht Helle wird weiß, die Schrift schwarz
        teil = teil.point(lambda p: 0 if p > 205 else 255)
    puffer = io.BytesIO()
    teil.save(puffer, 'PNG')
    aus = subprocess.run(['tesseract', 'stdin', 'stdout', '--psm', '11', 'tsv'], input=puffer.getvalue(), capture_output=True).stdout.decode('utf-8', 'replace')
    liste = []
    for z in csv.DictReader(io.StringIO(aus), delimiter='\t', quoting=csv.QUOTE_NONE):
        if (z.get('text') or '').strip():
            liste.append((z['text'].strip(), k[0] + (int(z['left']) + int(z['width']) / 2) / 3, k[1] + (int(z['top']) + int(z['height']) / 2) / 3))
    return liste


def text(liste):
    return ' '.join(w for w, _, _ in liste)


def roter_punkt(b):
    """Mitte des roten Live-Punkts (#FF5C5C) in der unteren Bildhälfte, linkes Viertel"""
    w, h = b.size
    px = b.load()
    treffer = [(x, y) for y in range(h // 2, h) for x in range(0, w // 4)
               if px[x, y][0] > 240 and 75 < px[x, y][1] < 110 and 75 < px[x, y][2] < 110]
    if len(treffer) < 20:
        return None
    xs, ys = sorted(x for x, _ in treffer), sorted(y for _, y in treffer)
    return xs[len(xs) // 2], ys[len(ys) // 2]


def tipp(x, y):
    sh(f'input tap {int(x)} {int(y)}')


def leiste_da(b):
    """Steht die Wiedergabeleiste im Bild? (lavendelfarbener Balken #9AA4FF in der unteren Hälfte)"""
    w, h = b.size
    px = b.load()
    for y in range(h // 2, h, 2):
        if sum(1 for x in range(0, w, 2) if abs(px[x, y][0] - 154) < 14 and abs(px[x, y][1] - 164) < 14 and px[x, y][2] > 235) > w * 0.06:
            return True
    return False


def antippen():
    w, h = groesse()
    tipp(w * 0.5, h * 0.28)


def leiste(name):
    """Leiste einblenden und fotografieren; der Emulator reagiert unter Last verzögert -> mehrmals schauen"""
    b = None
    for _ in range(4):
        time.sleep(4)  # sicher ausgeblendet
        antippen()
        for _ in range(4):
            time.sleep(0.3)
            b = foto(name)
            if leiste_da(b):
                return b
    print('Leiste nicht gesehen:', name)
    return b


def bediene(aktion, pruefung, frist=6):
    """Leiste einblenden, gleich danach [aktion]; wiederholen, bis [pruefung] stimmt"""
    for pause in (0.7, 1.2, 0.4, 1.7, 0.9):
        time.sleep(4)
        if pruefung():  # kam verspätet: nicht noch einmal tippen, das träfe schon das Geöffnete
            return True
        antippen()
        time.sleep(pause)
        aktion()
        if warte(pruefung, frist):
            return True
    return False


def zuletzt():
    """letzte Meldung der Live-Leiste: „live“ oder „-0:10“"""
    m = meldungen()
    return m[-1].split()[-1] if m else None


def groesse():
    b = Image.open(io.BytesIO(adb('exec-out', 'screencap', '-p', text=False)))
    return b.size


def meldungen():
    return [z.split('KinoLel Live-TV: ', 1)[1].strip() for z in adb('logcat', '-d').splitlines() if 'KinoLel Live-TV: ' in z]


def bewegt(name):
    werte = []
    for _ in range(5):
        bilder = []
        for teil in 'ab':
            b = ImageOps.grayscale(foto(f'{name}-{teil}'))
            w, h = b.size
            bilder.append(b.crop((int(w * .3), int(h * .35), int(w * .7), int(h * .6))))
            time.sleep(2)
        werte.append((round(ImageStat.Stat(ImageChops.difference(*bilder)).mean[0], 2), round(ImageStat.Stat(bilder[1]).stddev[0], 1)))
        if werte[-1][0] > 0.3 and werte[-1][1] > 3:
            return True, werte
    return False, werte


def unten(b):
    return worte(b, (0, 0.68, 1, 1))


def zeiten(liste):
    return re.findall(r'(?<![-\d:])\d{1,2}:\d\d(?::\d\d)?(?![\d:])', text(liste))


def abstand(b):
    """Zahl rechts neben der Leiste in Sekunden (das Minus liest die Texterkennung nicht sicher, es steht in den Meldungen)"""
    h = b.size[1]
    mitte = LEISTE_Y[0] / h
    m = re.search(r'(\d+):(\d\d)', text(worte(b, (0.86, mitte - 0.035, 1, mitte + 0.035))))
    return int(m[1]) * 60 + int(m[2]) if m else None


LEISTE_Y = [0]


def steht_da(b, kasten, wort):
    """Ein bestimmtes Wort lesen; kurze Namen wie „ZDF“ erkennt tesseract nicht in jeder Größe"""
    w, h = b.size
    teil = ImageOps.grayscale(b.crop((int(kasten[0] * w), int(kasten[1] * h), int(kasten[2] * w), int(kasten[3] * h))))
    for mal in (2, 3, 4):
        for grenze in (190, 225):
            puffer = io.BytesIO()
            teil.resize((teil.width * mal, teil.height * mal)).point(lambda p: 0 if p > grenze else 255).save(puffer, 'PNG')
            for psm in ('7', '6', '11'):
                gelesen = subprocess.run(['tesseract', 'stdin', 'stdout', '--psm', psm], input=puffer.getvalue(), capture_output=True).stdout.decode('utf-8', 'replace')
                if wort.lower() in gelesen.lower():
                    return gelesen.strip()
    return None


def suche(b, muster):
    """Wort im ganzen Bild finden, helle Schrift zuerst: (x, y)"""
    for hell in (True, False):
        for w, x, y in worte(b, (0, 0, 1, 1), hell):
            if re.search(muster, w, re.I):
                return x, y
    return None


def vorschau_beim_ziehen(name):
    """Film anhalten (Leiste bleibt dann stehen), Zeitleiste greifen und ziehen: (App hat Bilder gezeigt, Meldungen)"""
    def gezeigt():
        return [z.split('KinoLel Vorschaubilder: ', 1)[1].strip() for z in adb('logcat', '-d').splitlines() if 'KinoLel Vorschaubilder: Bild ' in z]
    vorher = len(gezeigt())
    def angehalten():
        text_ = sh('dumpsys media_session')
        m = re.search(r'state=PlaybackState \{state=\w*\(?(\d+)', text_[max(0, text_.find('package=' + PAKET)):])
        return bool(m) and m.group(1) == '2'
    for befehl in ('cmd media_session dispatch pause', 'input keyevent KEYCODE_MEDIA_PAUSE', 'cmd media_session dispatch pause'):
        sh(befehl)
        time.sleep(3)
        if angehalten():
            break
    print('angehalten:', angehalten(), flush=True)
    breite, hoehe = map(int, re.findall(r'(\d+)x(\d+)', sh('wm size'))[-1])
    m = None
    for _ in range(8):
        sh('rm -f /sdcard/kl-leiste.xml; timeout 30 uiautomator dump /sdcard/kl-leiste.xml')
        xml = sh('cat /sdcard/kl-leiste.xml')
        m = re.search(r'resource-id="[^"]*exo_progress"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml)
        if m:
            break
        if '<hierarchy' not in xml:  # nichts gelesen: nicht tippen, sonst verschwindet die Leiste wieder
            time.sleep(2)
            continue
        sh(f'input tap {min(breite, hoehe) // 2} {min(breite, hoehe) // 3}')
        time.sleep(2)
    if not m:
        bild(name + '-ohne-leiste')
        return False, 'Leiste nicht gefunden'
    x1, y1, x2, y2 = map(int, m.groups())
    y = (y1 + y2) // 2
    # Vorn loslassen: Kurze Testfilme wären sonst gleich zu Ende, und das nächste „Zurück“ schlösse statt des Players die App
    sh(f'input motionevent DOWN {x1 + (x2 - x1) * 4 // 5} {y}')
    for n, anteil in enumerate((0.75, 0.6, 0.4, 0.2)):
        sh(f'input motionevent MOVE {int(x1 + (x2 - x1) * anteil)} {y}')
        time.sleep(2)
        bild(f'{name}-{n}')
    sh(f'input motionevent UP {int(x1 + (x2 - x1) * 0.2)} {y}')
    time.sleep(1)
    sh('cmd media_session dispatch play')
    neu = gezeigt()[vorher:]
    return bool(neu), neu[:4]


def spiele(cdp, item):
    cdp.js("""(async()=>{const a=ApiClient;const s=(await a.getSessions({deviceId:a.deviceId()}))||[];
      const x=s.find(v=>v.DeviceId===a.deviceId());await a.sendPlayCommand(x.Id,{ItemIds:%s,PlayCommand:'PlayNow'});return true})()""" % json.dumps(item))


def ablauf():
    global DICHTE
    cdp = None
    try:
        sh('settings put global hide_error_dialogs 1')
        sh(f'pm clear {PAKET}')
        for recht in ('BLUETOOTH_CONNECT', 'POST_NOTIFICATIONS'):
            sh(f'pm grant {PAKET} android.permission.{recht}')
        sh(f'cmd locale set-app-locales {PAKET} --locales de-DE')
        # Startbildschirm aus: Er hängt unter Last und verdeckt dann die App; Vollbild-Hinweis von Android vorab bestätigen
        sh('pm disable-user --user 0 com.google.android.apps.nexuslauncher')
        sh('settings put secure immersive_mode_confirmations confirmed')
        time.sleep(10)  # die Systemoberfläche startet danach einmal neu
        sh('wm size 720x1600')
        sh('wm density 280')
        DICHTE = 280 / 160
        adb('logcat', '-c')
        adb('shell', 'am', 'start', '-W', '-n', START)
        cdp = Seite()
        if not merke('WebView erreichbar', cdp.cdp):
            return
        warten(cdp, "!!document.querySelector('#txtManualName')", 90)
        if not merke('Angemeldet', anmelden(cdp)):
            bild('00-anmeldung')
            return
        time.sleep(5)
        sender = cdp.js("(async()=>{const a=ApiClient;const r=await a.getJSON(a.getUrl('LiveTv/Channels',{userId:a.getCurrentUserId()}));"
                        "return r.Items.map(i=>({id:i.Id,name:i.Name,nr:+(i.ChannelNumber||i.Number||999)})).sort((x,y)=>x.nr-y.nr)})()") or []
        if not merke('Sender vorhanden', len(sender) >= 8, [s['name'] for s in sender]):
            return
        # ZDF und 3sat: 720p, der Emulator rechnet das Bild ohne Grafikkarte
        erster, zweiter = (next((s for s in sender if s['name'] == n), None) for n in ('ZDF', '3sat'))

        # Mit 432p starten: weniger Arbeit für den Emulator, die Auflösung wird unten gewechselt
        print('Startqualität:', cdp.js("(function(){var s=window.ExoPlayer.appSettings;[true,false].forEach(function(n){"
                                       "s.enableAutomaticBitrateDetection(n,'Video',false);s.maxStreamingBitrate(n,'Video',420000)});return s.maxStreamingBitrate(false,'Video')})()"))

        # 1. Einschalten
        spiele(cdp, erster['id'])
        merke('Sender startet', warte(lambda: cdp.js(LAEUFT) == erster['name'], 60), cdp.js(LAEUFT))
        merke('Bild läuft', *bewegt('01-hochkant'))
        b = leiste('02-leiste-hochkant')
        merke('Hochkant: Leiste mit rotem Live-Punkt', roter_punkt(b), roter_punkt(b))
        merke('App noch im Vordergrund', PAKET in sh('dumpsys activity activities | grep -m1 ResumedActivity'))
        sh('settings put system accelerometer_rotation 0')
        sh('settings put system user_rotation 1')
        time.sleep(6)
        time.sleep(20)  # genug Vorlauf zum Zurückspulen
        b = leiste('03-leiste-live')
        w, h = b.size
        punkt = roter_punkt(b)
        LEISTE_Y[0] = punkt[1] if punkt else h * 0.78
        u, o = unten(b), worte(b, (0, 0, 0.6, 0.4))
        merke('Live: „Live“ links in der Leiste', punkt and any(re.match('l[il1]ve', x, re.I) for x, _, _ in u), text(u))
        merke('Live: keine Zeiten wie 00:58/01:06, kein Abstand', not zeiten(u) and abstand(b) is None, text(u))
        titel = steht_da(b, (0.115, 0.08, 0.5, 0.145), erster['name'])
        merke('Live: Titel ist der Sendername ohne Nummer', titel and not re.search(r'\d', titel), titel)
        programm = next(((x, y) for t, x, y in o if t.lower().startswith('programm')), None)
        merke('Live: Knopf „Programm“ oben links', programm, text(o))
        if not (punkt and programm):
            return
        rand = punkt[0] - 16.5 * DICHTE   # Abstand durch Kameraloch/Systemleisten

        # 2. Zurückspulen: Doppeltipp links = 10 s zurück
        # Der Emulator führt zwei Tipps nicht immer innerhalb von 300 ms aus (am 02.01.2027 fünf Versuche hintereinander nicht)
        # -> mehr Versuche, abwechselnd überlappend und direkt nacheinander
        t = f'input tap {int(w * .2)} {int(h * .5)}'
        for art in ('0.12', 'nach', '0.08', 'nach', '0.16', 'nach', '0.1', 'nach', '0.2', 'nach'):
            time.sleep(4)
            sh(f'{t}; {t}' if art == 'nach' else f'{t} & sleep {art}; {t}; wait')
            if warte(lambda: zuletzt() != 'live', 5):
                break
        b = leiste('04-zurueckgespult')
        ab = abstand(b)
        merke('Zurückgespult: Abstand mit Minus', ab is not None and 8 <= ab <= 60 and zuletzt().startswith('-'), f'{ab} s | {text(unten(b))} | {meldungen()[-3:]}')
        merke('Zurückgespult: Punkt nicht mehr rot', roter_punkt(b) is None)
        bediene(lambda: tipp(punkt[0] + 20 * DICHTE, punkt[1]), lambda: zuletzt() == 'live')
        b = leiste('06-wieder-live')
        merke('Tipp auf „Live“: wieder live, keine Zahl', roter_punkt(b) and abstand(b) is None, f'{text(unten(b))} | {meldungen()[-3:]}')
        # Ziehen am Balken zur Mitte
        bediene(lambda: sh(f'input swipe {int(w - rand - 20 * DICHTE)} {punkt[1]} {int(w * .5)} {punkt[1]} 500'), lambda: zuletzt() != 'live')
        b = leiste('08-gezogen')
        gezogen = abstand(b)
        merke('Balken gezogen: Abstand mit Minus', gezogen is not None and gezogen >= 10 and zuletzt().startswith('-'), f'{gezogen} s | {text(unten(b))} | {meldungen()[-3:]}')
        merke('Bild läuft nach dem Zurückspulen', *bewegt('09-nach-ziehen'))

        # 3. Programm
        namen = [s['name'].split()[0].lower() for s in sender]

        def zu_sehen():
            """Sendernamen in der Programmübersicht"""
            gelesen = {x.lower() for x, _, _ in worte(foto('11-programm'), (0, 0, 0.35, 1))}
            return [n for n in namen if n in gelesen]

        def offen():
            return len(zu_sehen()) >= 3
        merke('Programm öffnet sich: Sender in der Liste', bediene(lambda: tipp(*programm), offen), zu_sehen())
        sh('input keyevent KEYCODE_BACK')
        merke('Zurück schließt nur die Programmübersicht', warte(lambda: not offen(), 15) and cdp.js(LAEUFT) == erster['name'], cdp.js(LAEUFT))
        bediene(lambda: tipp(*programm), offen)
        ziel = suche(foto('12-programm'), '^' + re.escape(zweiter['name']) + '$')
        if merke('Programm: 3sat in der Liste', ziel, ziel):
            tipp(*ziel)
            merke('Senderwechsel aus dem Programm', warte(lambda: cdp.js(LAEUFT) == zweiter['name'], 40), cdp.js(LAEUFT))
            merke('Bild läuft nach dem Senderwechsel', *bewegt('13-gewechselt'))
            b = leiste('14-leiste-gewechselt')
            titel = steht_da(b, (0.115, 0.08, 0.5, 0.145), zweiter['name'])
            merke('Nach dem Wechsel live, Titel passt', roter_punkt(b) and abstand(b) is None and titel, f'{titel} | {meldungen()[-3:]}')
            merke('Beim Wechsel kein alter Abstand', not any(m.startswith(zweiter['name'] + ' -') for m in meldungen()), meldungen()[-4:])

        # 4. Qualität (vierter Knopf von links, Untertitel-Knopf gibt es bei Sendern nicht)
        def menue():
            return suche(foto('16-qualitaet'), r'^432p$') is not None
        merke('Qualität: Menü mit Auflösungen', bediene(lambda: tipp(rand + (8 + 42 * 3 + 21) * DICHTE, punkt[1] + (67 - 29) * DICHTE), menue))
        b = foto('16-qualitaet')
        stufen = text(worte(b, (0, 0, 1, 1))) + ' ' + text(worte(b, (0, 0, 1, 1), False))
        merke('Qualität: Automatisch mit Auflösung, keine Mbit', re.search(r'Automatisch', stufen) and '720p' in stufen and 'bps' not in stufen,
              re.findall(r'\S*(?:\d+p|bps|utomati)\S*', stufen))
        ziel = suche(b, r'^Automatisch')
        if ziel:
            adb('logcat', '-c')
            tipp(*ziel)
            groessen = []

            def gross():
                groessen[:] = re.findall(r'videoSize \[[^\]]*?w=(\d+), h=(\d+)\]', adb('logcat', '-d'))
                return bool(groessen) and int(groessen[-1][1]) == 720
            merke('Gewählte Auflösung kommt an (432p -> 720p)', warte(gross, 45), groessen[-3:])
            merke('Bild läuft in 720p', *bewegt('17-720p'))
            b = leiste('18-leiste-720p')
            merke('Nach dem Qualitätswechsel live', roter_punkt(b) and abstand(b) is None, text(unten(b)))
        else:
            sh('input keyevent KEYCODE_BACK')

        # Beenden: zurück zur Oberfläche, Server weiß Bescheid
        time.sleep(3)
        sh('input keyevent KEYCODE_BACK')
        merke('Zurück beendet den Sender', warte(lambda: not cdp.js(LAEUFT), 30), cdp.js(LAEUFT))

        # 5. Film: normale Leiste
        film = cdp.js("(async()=>{const a=ApiClient;const r=await a.getItems(a.getCurrentUserId(),{searchTerm:'Cars',IncludeItemTypes:'Movie',Recursive:true,Limit:20,Fields:'Trickplay'});"
                      "const i=r.Items.find(x=>x.Name==='Cars')||r.Items[0];return i&&{id:i.Id,name:i.Name,stand:(i.UserData||{}).PlaybackPositionTicks||0,gesehen:!!(i.UserData||{}).Played}})()")
        if merke('Testfilm gefunden', film, film and film['name']):
            time.sleep(3)
            spiele(cdp, film['id'])
            warte(lambda: cdp.js(LAEUFT) == film['name'], 60)
            time.sleep(6)
            da, meldung = vorschau_beim_ziehen('21-vorschau')
            merke('Film: Vorschaubild beim Ziehen der Zeitleiste', da, meldung)
            b = Image.open(os.path.join(AUS, '21-vorschau-1.png')).convert('RGB') if da else foto('20-film')
            u = unten(b)
            merke('Film: normale Leiste mit Zeiten, ohne „Live“', len(zeiten(u)) >= 2 and not roter_punkt(b) and 'programm' not in text(worte(b, (0, 0, .6, .4))).lower(), text(u))
            time.sleep(6)
            merke('Film läuft nach dem Ziehen weiter', warte(lambda: cdp.js(LAEUFT) == film['name'], 10))
            sh('input keyevent KEYCODE_BACK')
            time.sleep(6)
            # Stand des Hilfskontos wie vorher
            print('Stand zurück:', cdp.js("""(async()=>{const a=ApiClient;const r=await fetch(a.getUrl('UserItems/%s/UserData'),{method:'POST',
                headers:{'Content-Type':'application/json','Authorization':'MediaBrowser Token="'+a.accessToken()+'"'},
                body:JSON.stringify({PlaybackPositionTicks:%d,Played:%s})});return r.status})()""" % (film['id'], film['stand'], 'true' if film['gesehen'] else 'false')))
    finally:
        sh('settings put system user_rotation 0')
        print('Hänger:', [z[:200] for z in adb('logcat', '-d').splitlines() if 'ANR in' in z or 'am_anr' in z][:5])
        if cdp:
            try:
                print('Abmelden:', cdp.js("(window.ApiClient&&ApiClient.accessToken()?ApiClient.logout():Promise.resolve()).then(function(){return 'ok'},function(){return 'Fehler'})"))
            except Exception as e:  # noqa: BLE001
                print('Abmelden:', type(e).__name__)


try:
    if PW:
        ablauf()
    else:
        merke('KINOLEL_TEST_PW vorhanden', False)
except Exception as e:  # noqa: BLE001
    import traceback
    traceback.print_exc()
    merke('Ablauf', False, f'{type(e).__name__}: {e}')
absturz = adb('logcat', '-d', '-b', 'crash')
eigene = [z for z in absturz.splitlines() if re.search(r'Process: ' + re.escape(PAKET) + r'(, |$)', z)]
merke('App ohne Absturz', not eigene, eigene[:3])
with open(os.path.join(AUS, 'ergebnis.json'), 'w', encoding='utf-8') as f:
    json.dump(ergebnis, f, ensure_ascii=False, indent=1, default=str)
with open(os.path.join(AUS, 'protokoll.txt'), 'w', encoding='utf-8') as f:
    zeilen = '\n'.join(z for z in adb('logcat', '-d').splitlines() if re.search(r'KinoLel|AndroidRuntime|EventLogger', z))
    f.write(re.sub(r'(api_key|ApiKey|Token|access_?token)(["\']?\s*[=:]\s*["\']?)[A-Za-z0-9._-]{12,}', r'\1\2***', zeilen, flags=re.I)[-200000:])
sys.exit(0)
