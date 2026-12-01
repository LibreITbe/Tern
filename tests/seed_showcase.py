#!/usr/bin/env python3
"""Showcase data on top of seed_demo.py: something for every Tern feature, for
screenshots and trying things by hand (stdlib only; see scripts/demo.sh).
NEVER point this at a real server.

Adds:
  - a second own account for Alice: alice@jansen.test (personal mail, calendar, contacts)
  - a team mailbox support@tern.test, its Inbox shared with alice and bob
    (assigned conversations, team notes)
  - in alice@tern.test: bookings and parcels with smart cards (flight, hotel, train,
    restaurant, concert, rental car, parcel), a one-time code, invoices with real
    PDFs, dates in mail, a signature with contact details, mail to masked addresses,
    a misleading link, a risky attachment, a designed newsletter with embedded
    pictures, robot notifications, photos for the gallery, labels, reply later,
    a muted conversation, follow-ups, snoozed and scheduled mail, templates,
    a Screener folder, filters + masked addresses (filters JSON), private notes,
    synced settings (labels, VIPs, saved searches, world clocks, briefing,
    invoice collector), contacts with job titles, birthdays, duplicates and
    groups, events with video calls and an invitation with one
"""

import base64
import json
import os
import random
import struct
import sys
import time
import urllib.error
import urllib.request
import zlib
from datetime import datetime, timedelta, timezone
from email.message import EmailMessage
from email.utils import format_datetime, make_msgid

BASE = os.environ.get("TERN_STALWART_URL", "http://127.0.0.1:18080")
if not BASE.startswith(("http://127.0.0.1", "http://localhost")):
    sys.exit("seed_showcase.py only runs against a local test server")
BOB_PW = os.environ.get("BOB_APP_PASSWORD", "")

random.seed(11)
NOW = datetime.now(timezone.utc).replace(second=0, microsecond=0)
TODAY = NOW.date()
TZ = "Europe/Amsterdam"

USING = [
    "urn:ietf:params:jmap:core",
    "urn:ietf:params:jmap:mail",
    "urn:ietf:params:jmap:submission",
    "urn:ietf:params:jmap:calendars",
    "urn:ietf:params:jmap:contacts",
    "urn:ietf:params:jmap:filenode",
    "urn:ietf:params:jmap:mail:share",
    "urn:ietf:params:jmap:principals",
    "urn:ietf:params:jmap:sieve",
]


# ---------------------------------------------------------------- plumbing
class Client:
    def __init__(self, user, password):
        self.user = user
        self.auth = "Basic " + base64.b64encode(f"{user}:{password}".encode()).decode()
        self.session = self.http("GET", f"{BASE}/jmap/session")
        self.account = self.session["primaryAccounts"]["urn:ietf:params:jmap:mail"]
        self.upload_url = self.session["uploadUrl"].replace("{accountId}", self.account)

    def http(self, method, url, body=None, content_type="application/json"):
        for attempt in range(8):
            req = urllib.request.Request(url, data=body, method=method)
            req.add_header("Authorization", self.auth)
            if body is not None:
                req.add_header("Content-Type", content_type)
            try:
                with urllib.request.urlopen(req, timeout=30) as resp:
                    return json.load(resp)
            except urllib.error.HTTPError as e:
                if e.code in (429, 401) and attempt < 7:
                    time.sleep(2 + attempt * 2)
                    continue
                raise SystemExit(f"{method} {url}: {e.code} {e.read()[:500]!r}")

    def call(self, calls, strict=True):
        calls = [[n, {"accountId": self.account, **a}, str(i)] for i, (n, a) in enumerate(calls)]
        res = self.http("POST", f"{BASE}/jmap/", json.dumps({"using": USING, "methodCalls": calls}).encode())
        out = []
        for name, args, _ in res["methodResponses"]:
            bad = name == "error" or args.get("notCreated") or args.get("notUpdated")
            if bad and strict:
                sys.exit(f"JMAP call failed: {json.dumps(res)[:2000]}")
            if bad:
                print(f"  warning: {json.dumps(args)[:400]}", file=sys.stderr)
            out.append(args)
        return out

    def one(self, method, args, strict=True):
        return self.call([(method, args)], strict)[0]

    def upload(self, data, content_type):
        return self.http("POST", self.upload_url, data, content_type)["blobId"]

    def boxes(self):
        return self.one("Mailbox/get", {"properties": ["name", "role", "parentId"]})["list"]

    def role(self, role, name):
        """The mailbox with this role (created when missing)."""
        for m in self.boxes():
            if m.get("role") == role:
                return m["id"]
        return self.one("Mailbox/set", {"create": {"r": {"name": name, "role": role}}})["created"]["r"]["id"]

    def folder(self, name, parent=None):
        for m in self.boxes():
            if m["name"] == name and m.get("parentId") == parent:
                return m["id"]
        return self.one("Mailbox/set", {"create": {"f": {"name": name, "parentId": parent}}})["created"]["f"]["id"]

    def import_all(self, items):
        """items: [(key, EmailMessage, {mailboxId: True}, [keywords], datetime)] → {key: {id, threadId}}."""
        out, batch, keys = {}, {}, []
        for i, (key, m, boxes, keywords, at) in enumerate(sorted(items, key=lambda x: x[4])):
            batch[key] = {"blobId": self.upload(m.as_bytes(), "message/rfc822"), "mailboxIds": boxes,
                          "keywords": {k: True for k in keywords}, "receivedAt": utc(at)}
            if len(batch) == 40 or i == len(items) - 1:
                out.update(self.one("Email/import", {"emails": batch}).get("created", {}))
                batch = {}
        return out


def admin(calls):
    req = urllib.request.Request(f"{BASE}/jmap/", method="POST", data=json.dumps(
        {"using": ["urn:ietf:params:jmap:core", "urn:stalwart:jmap"], "methodCalls": calls}).encode())
    req.add_header("Authorization", "Basic " + base64.b64encode(b"admin:tern-admin-pw").decode())
    req.add_header("Content-Type", "application/json")
    with urllib.request.urlopen(req, timeout=15) as r:
        return json.load(r)["methodResponses"]


def utc(at):
    return at.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def ago(**kw):
    return NOW - timedelta(**kw)


def day(offset):
    return (TODAY + timedelta(days=offset)).isoformat()


# ---------------------------------------------------------------- content helpers
def pdf(title, lines=()):
    """A real one-page PDF (Helvetica text), so the PDF viewer shows something."""
    def esc(s):
        s = s.replace("€", "EUR ").encode("latin-1", "replace").decode("latin-1")
        return s.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")

    text = [f"BT /F1 22 Tf 60 770 Td ({esc(title)}) Tj ET", "0.31 0.27 0.9 rg 60 750 475 3 re f", "0 0 0 rg",
            "BT /F1 11 Tf 60 720 Td 16 TL"]
    text += [f"({esc(line)}) Tj T*" for line in lines]
    text.append("ET")
    stream = "\n".join(text).encode("latin-1")
    objs = [
        b"<< /Type /Catalog /Pages 2 0 R >>",
        b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>",
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
        b"<< /Length %d >>\nstream\n" % len(stream) + stream + b"\nendstream",
    ]
    out, offsets = b"%PDF-1.4\n", []
    for i, o in enumerate(objs):
        offsets.append(len(out))
        out += b"%d 0 obj\n" % (i + 1) + o + b"\nendobj\n"
    xref = len(out)
    out += b"xref\n0 %d\n0000000000 65535 f \n" % (len(objs) + 1)
    out += b"".join(b"%010d 00000 n \n" % o for o in offsets)
    out += b"trailer\n<< /Size %d /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n" % (len(objs) + 1, xref)
    return out


def pdf_form(title, lines, fields, checks=()):
    """A one-page PDF with fillable text fields (AcroForm): fields = [(name, x, y, w)];
    checks = [(label, x, y)] checkboxes (with On/Off appearances, like real forms)."""
    def esc(s):
        return s.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")
    text = [f"BT /F1 20 Tf 60 770 Td ({esc(title)}) Tj ET", "BT /F1 11 Tf 60 730 Td 16 TL"]
    text += [f"({esc(line)}) Tj T*" for line in lines]
    text.append("ET")
    for (name, x, y, w) in fields:
        text.append(f"BT /F1 10 Tf {x} {y + 18} Td ({esc(name)}) Tj ET")
        text.append(f"0.6 g {x} {y - 2} {w} 0.8 re f 0 g")
    for (label, x, y) in checks:
        text.append(f"BT /F1 10 Tf {x + 16} {y + 2} Td ({esc(label)}) Tj ET")
    stream = "\n".join(text).encode("latin-1")
    first_field = 9
    widgets = []
    for i, (name, x, y, w) in enumerate(fields):
        widgets.append(f"<< /Type /Annot /Subtype /Widget /FT /Tx /T ({esc(name)}) /Rect [{x} {y} {x + w} {y + 16}] /F 4 "
                       f"/P 3 0 R /DA (/Helv 11 Tf 0 g) /MK << >> >>".encode("latin-1"))
    for i, (label, x, y) in enumerate(checks):
        widgets.append(f"<< /Type /Annot /Subtype /Widget /FT /Btn /T (check{i + 1}) /TU ({esc(label)}) /Rect [{x} {y} {x + 11} {y + 11}] "
                       f"/F 4 /P 3 0 R /V /Off /AS /Off /MK << /BC [0] /BG [1] >> /AP << /N << /Yes 7 0 R /Off 8 0 R >> >> >>".encode("latin-1"))
    refs = " ".join(f"{first_field + i} 0 R" for i in range(len(widgets)))
    box = b"0 G 0.8 w 0.4 0.4 10.2 10.2 re S"
    yes = box + b" 0 g 2 6 m 4.5 3 l 9 9 l 8 9.6 l 4.5 4.6 l 3 6.8 l f"
    objs = [
        f"<< /Type /Catalog /Pages 2 0 R /AcroForm << /Fields [{refs}] /DA (/Helv 11 Tf 0 g) /DR << /Font << /Helv 6 0 R >> >> /NeedAppearances true >> >>".encode(),
        b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R /Annots [{refs}] >>".encode(),
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
        b"<< /Length %d >>\nstream\n" % len(stream) + stream + b"\nendstream",
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>",
        b"<< /Type /XObject /Subtype /Form /BBox [0 0 11 11] /Length %d >>\nstream\n" % len(yes) + yes + b"\nendstream",
        b"<< /Type /XObject /Subtype /Form /BBox [0 0 11 11] /Length %d >>\nstream\n" % len(box) + box + b"\nendstream",
    ] + widgets
    out, offsets = b"%PDF-1.4\n", []
    for i, o in enumerate(objs):
        offsets.append(len(out))
        out += b"%d 0 obj\n" % (i + 1) + o + b"\nendobj\n"
    xref = len(out)
    out += b"xref\n0 %d\n0000000000 65535 f \n" % (len(objs) + 1)
    out += b"".join(b"%010d 00000 n \n" % o for o in offsets)
    out += b"trailer\n<< /Size %d /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n" % (len(objs) + 1, xref)
    return out


def png_rows(w, h, pixel):
    raw = b"".join(b"\x00" + b"".join(bytes(pixel(x, y)) for x in range(w)) for y in range(h))

    def chunk(kind, data):
        c = struct.pack(">I", len(data)) + kind + data
        return c + struct.pack(">I", zlib.crc32(kind + data) & 0xFFFFFFFF)

    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(raw, 6)) + chunk(b"IEND", b""))


def mix(a, b, t):
    return tuple(int(a[i] + (b[i] - a[i]) * t) for i in range(3))


def landscape(w, h, sky_top, sky_bottom, land, sun=None, seed=0):
    """A simple picture: sky gradient, a sun, two rolling hills, water."""
    import math
    rnd = random.Random(seed)
    p1, p2 = rnd.uniform(0, 6), rnd.uniform(0, 6)
    sx, sy, sr = (sun or (0.7, 0.35, 0.08))
    far = mix(land, sky_bottom, 0.45)

    def pixel(x, y):
        u, v = x / w, y / h
        hill1 = 0.62 + 0.06 * math.sin(u * 5 + p1) + 0.03 * math.sin(u * 13 + p2)
        hill2 = 0.72 + 0.05 * math.sin(u * 3 + p2) + 0.02 * math.sin(u * 17 + p1)
        if v > hill2:
            return mix(land, (20, 30, 30), min(1, (v - hill2) * 2.2))
        if v > hill1:
            return far
        d = math.hypot((u - sx) * w / h, v - sy)
        c = mix(sky_top, sky_bottom, v / hill1)
        if d < sr:
            return mix((255, 244, 214), c, max(0, (d - sr * 0.85) / (sr * 0.15)))
        if d < sr * 3:
            return mix(c, (255, 226, 180), 0.25 * (1 - (d - sr) / (sr * 2)))
        return c

    return png_rows(w, h, pixel)


def avatar(seed):
    rnd = random.Random(seed)
    a = (rnd.randint(60, 220), rnd.randint(60, 220), rnd.randint(60, 220))
    b = (rnd.randint(30, 160), rnd.randint(30, 160), rnd.randint(60, 220))
    return png_rows(96, 96, lambda x, y: mix(a, b, (x + y) / 192))


def mail(sender, to, subject, at, body, html=None, cc=None, msgid=None, reply_to=None, headers=None):
    m = EmailMessage()
    m["From"] = sender
    m["To"] = ", ".join(to) if isinstance(to, list) else to
    if cc:
        m["Cc"] = ", ".join(cc)
    m["Subject"] = subject
    m["Date"] = format_datetime(at)
    m["Message-ID"] = msgid or make_msgid(domain=sender.split("@")[-1].rstrip(">"))
    if reply_to:
        m["In-Reply-To"] = reply_to[-1]
        m["References"] = " ".join(reply_to)
    for k, v in (headers or {}).items():
        m[k] = v
    m.set_content(body)
    if html:
        m.add_alternative(html, subtype="html")
    return m


def ld(obj):
    return f'<script type="application/ld+json">{json.dumps(obj)}</script>'


def branded(brand, colour, title, rows, data=None, footer=""):
    """A designed transactional mail: header bar, title, a details table."""
    trs = "".join(f"<tr><td style='padding:6px 0;color:#6b7280'>{k}</td><td style='padding:6px 0;font-weight:600'>{v}</td></tr>" for k, v in rows)
    return f"""<html><head>{ld(data) if data else ''}</head>
<body style="margin:0;background:#f3f4f6;font-family:Helvetica,Arial,sans-serif;color:#111827">
<table width="100%" cellpadding="0" cellspacing="0"><tr><td align="center" style="padding:24px">
<table width="560" cellpadding="0" cellspacing="0" style="background:#ffffff;border-radius:10px;overflow:hidden">
<tr><td style="background:{colour};color:#fff;padding:18px 28px;font-size:20px;font-weight:700">{brand}</td></tr>
<tr><td style="padding:28px"><h2 style="margin:0 0 16px">{title}</h2>
<table cellpadding="0" cellspacing="0" style="font-size:14px">{trs}</table>
<p style="font-size:13px;color:#6b7280;margin-top:24px">{footer}</p></td></tr></table>
</td></tr></table></body></html>"""


def iso_local(d, hm, offset="+01:00"):
    return f"{d}T{hm}:00{offset}"


# ---------------------------------------------------------------- accounts
ME = "Alice Jansen <alice@tern.test>"
ME_HOME = "Alice Jansen <alice@jansen.test>"


def ensure_users():
    r = admin([["x:Domain/get", {"ids": None}, "0"], ["x:Account/get", {"ids": None}, "1"]])
    domains = {d["name"]: d["id"] for d in r[0][1]["list"]}
    accounts = {a["name"] for a in r[1][1]["list"]}
    calls = []
    if "jansen.test" not in domains:
        calls.append(["x:Domain/set", {"create": {"j": {"name": "jansen.test"}}}, "d"])
    create = {}
    user = lambda name, dom, pw: {"@type": "User", "name": name, "domainId": dom,
                                  "credentials": {"0": {"@type": "Password", "secret": pw}},
                                  "roles": {"@type": "User"}, "permissions": {"@type": "Inherit"}}
    if "support" not in accounts:
        create["support"] = user("support", domains["tern.test"], "support-test-pw")
    if "alice.home" not in accounts:
        # Login alice@jansen.test (an alias on the new domain, see below).
        create["home"] = user("alice.home", domains.get("jansen.test", "#j"), "alice-home-pw")
    if create:
        calls.append(["x:Account/set", {"create": create}, "a"])
    if calls:
        res = admin(calls)
        for name, args, _ in res:
            if name == "error" or args.get("notCreated"):
                sys.exit(f"creating showcase users failed: {json.dumps(res)[:1500]}")


ensure_users()
alice = Client("alice@tern.test", "alice-test-pw")
home = Client("alice.home@jansen.test", "alice-home-pw")
support = Client("support@tern.test", "support-test-pw")
bob = Client("bob@tern.test", BOB_PW) if BOB_PW else None
HOME_ADDR = "alice.home@jansen.test"
ME_HOME = f"Alice Jansen <{HOME_ADDR}>"
home.one("Identity/set", {"update": {i["id"]: {"name": "Alice Jansen"} for i in home.one("Identity/get", {})["list"]}}, strict=False)
support.one("Identity/set", {"update": {i["id"]: {"name": "Tern Labs Support"} for i in support.one("Identity/get", {})["list"]}}, strict=False)

# ---------------------------------------------------------------- alice@tern.test: mail
A = {"inbox": alice.role("inbox", "Inbox"), "sent": alice.role("sent", "Sent"), "archive": alice.role("archive", "Archive"),
     "drafts": alice.role("drafts", "Drafts"), "junk": alice.role("junk", "Junk"),
     "snoozed": alice.role("snoozed", "Snoozed"), "travel": alice.folder("Travel"), "receipts": alice.folder("Receipts")}
A["screener"] = alice.folder("Screener")
A["templates"] = alice.folder("Templates")
items = []


def put(key, m, boxes, keywords, at, client_boxes=A):
    items.append((key, m, {client_boxes[b]: True for b in boxes}, keywords, at))


# Bookings, orders, parcels: smart cards and Orders & trips.
fl_day, hotel_in, hotel_out = TODAY + timedelta(days=12), TODAY + timedelta(days=12), TODAY + timedelta(days=16)
put("flight", mail("Northwind Air <bookings@northwind-air.example>", ME, "Your flight booking confirmation: Amsterdam → Lisbon", ago(days=3, hours=2),
                   "Your booking NW4K7Q is confirmed. Flight NW 1694, Amsterdam (AMS) 08:10 → Lisbon (LIS) 10:05.",
                   html=branded("Northwind Air", "#0e7490", "Your trip to Lisbon is booked",
                                [("Booking", "NW4K7Q"), ("Flight", "NW 1694"), ("Departs", f"{fl_day:%a %d %b}, 08:10 Amsterdam (AMS)"),
                                 ("Arrives", "10:05 Lisbon (LIS)"), ("Passenger", "Alice Jansen"), ("Seat", "14C")],
                                {"@context": "http://schema.org", "@type": "FlightReservation", "reservationNumber": "NW4K7Q",
                                 "reservationStatus": "http://schema.org/ReservationConfirmed",
                                 "underName": {"@type": "Person", "name": "Alice Jansen"},
                                 "reservationFor": {"@type": "Flight", "flightNumber": "1694",
                                                    "airline": {"@type": "Airline", "name": "Northwind Air", "iataCode": "NW"},
                                                    "departureAirport": {"@type": "Airport", "name": "Amsterdam Schiphol", "iataCode": "AMS"},
                                                    "departureTime": iso_local(fl_day, "08:10"),
                                                    "arrivalAirport": {"@type": "Airport", "name": "Lisbon Humberto Delgado", "iataCode": "LIS"},
                                                    "arrivalTime": iso_local(fl_day, "10:05", "+00:00")}},
                                "Check in online from 24 hours before departure.")),
    ["travel"], ["$seen", "$flagged"], ago(days=3, hours=2))
put("hotel", mail("Casa Miradouro <stay@miradouro.example>", ME, "Reservation confirmed: Casa Miradouro, Lisbon", ago(days=3, hours=1),
                  "Your reservation 88213 at Casa Miradouro is confirmed.",
                  html=branded("Casa Miradouro", "#b45309", "See you in Lisbon!",
                               [("Reservation", "88213"), ("Check-in", f"{hotel_in:%a %d %b} from 15:00"), ("Check-out", f"{hotel_out:%a %d %b} until 11:00"),
                                ("Room", "Double room with river view"), ("Address", "Rua da Saudade 14, Lisbon")],
                               {"@context": "http://schema.org", "@type": "LodgingReservation", "reservationNumber": "88213",
                                "reservationStatus": "http://schema.org/ReservationConfirmed",
                                "checkinTime": f"{hotel_in}T15:00:00+00:00", "checkoutTime": f"{hotel_out}T11:00:00+00:00",
                                "reservationFor": {"@type": "LodgingBusiness", "name": "Casa Miradouro",
                                                   "address": {"@type": "PostalAddress", "streetAddress": "Rua da Saudade 14", "addressLocality": "Lisbon", "addressCountry": "PT"}}})),
    ["travel"], ["$seen"], ago(days=3, hours=1))
tr_day = TODAY + timedelta(days=40)
put("train", mail("EuroRail <tickets@eurorail.example>", ME, "Your e-ticket: Amsterdam Centraal → Bruxelles-Midi", ago(days=6),
                  "Your train tickets for FOSDEM are attached.",
                  html=branded("EuroRail", "#7c3aed", "Your e-ticket",
                               [("Train", "EST 9316"), ("From", f"Amsterdam Centraal, {tr_day:%a %d %b} 07:16"), ("To", "Bruxelles-Midi, 09:08"), ("Coach / seat", "4 / 61")],
                               {"@context": "http://schema.org", "@type": "TrainReservation", "reservationNumber": "QX7HT2",
                                "reservationFor": {"@type": "TrainTrip", "trainNumber": "EST 9316", "provider": {"@type": "Organization", "name": "EuroRail"},
                                                   "departureStation": {"@type": "TrainStation", "name": "Amsterdam Centraal"}, "departureTime": iso_local(tr_day, "07:16"),
                                                   "arrivalStation": {"@type": "TrainStation", "name": "Bruxelles-Midi"}, "arrivalTime": iso_local(tr_day, "09:08")}})),
    ["travel"], ["$seen"], ago(days=6))
fri = TODAY + timedelta(days=(4 - TODAY.weekday()) % 7 or 7)
put("dinner", mail("De Kas <reservations@dekas.example>", ME, "Reservation confirmed for 4 people", ago(days=1, hours=5),
                   f"We look forward to welcoming you on {fri:%A %d %B} at 19:30.",
                   html=branded("Restaurant De Kas", "#15803d", "Your table is booked",
                                [("Date", f"{fri:%A %d %B}"), ("Time", "19:30"), ("Guests", "4"), ("Address", "Kamerlingh Onneslaan 3, Amsterdam")],
                                {"@context": "http://schema.org", "@type": "FoodEstablishmentReservation", "reservationNumber": "DK-5521",
                                 "startTime": iso_local(fri, "19:30"), "partySize": 4,
                                 "reservationFor": {"@type": "FoodEstablishment", "name": "Restaurant De Kas",
                                                    "address": {"@type": "PostalAddress", "streetAddress": "Kamerlingh Onneslaan 3", "addressLocality": "Amsterdam"}}})),
    ["inbox"], ["$seen"], ago(days=1, hours=5))
gig = TODAY + timedelta(days=24)
put("concert", mail("TicketHall <tickets@tickethall.example>", ME, "Your tickets: Northern Lights Orchestra", ago(days=9),
                    "Your 2 tickets are attached. Doors open at 19:00.",
                    html=branded("TicketHall", "#be123c", "Enjoy the show!",
                                 [("Event", "Northern Lights Orchestra"), ("Venue", "Muziekgebouw, Amsterdam"), ("Date", f"{gig:%a %d %b}, 20:15"), ("Tickets", "2 × row F")],
                                 {"@context": "http://schema.org", "@type": "EventReservation", "reservationNumber": "TH-90412",
                                  "reservationFor": {"@type": "MusicEvent", "name": "Northern Lights Orchestra", "startDate": iso_local(gig, "20:15"),
                                                     "location": {"@type": "Place", "name": "Muziekgebouw", "address": {"@type": "PostalAddress", "addressLocality": "Amsterdam"}}}})),
    ["inbox"], ["$seen"], ago(days=9))
car = TODAY + timedelta(days=13)
put("car", mail("DriveNow Rentals <noreply@drivenow.example>", ME, "Booking confirmation: your rental car in Lisbon", ago(days=2, hours=20),
                "Your Fiat 500 is ready for pick-up at Lisbon Airport.",
                html=branded("DriveNow", "#ea580c", "Your car is reserved",
                             [("Car", "Fiat 500 or similar"), ("Pick-up", f"{car:%a %d %b} 10:30, Lisbon Airport"), ("Return", f"{hotel_out:%a %d %b} 09:00")],
                             {"@context": "http://schema.org", "@type": "RentalCarReservation", "reservationNumber": "DN-31337",
                              "pickupTime": f"{car}T10:30:00+00:00", "dropoffTime": f"{hotel_out}T09:00:00+00:00",
                              "pickupLocation": {"@type": "Place", "name": "Lisbon Airport"},
                              "reservationFor": {"@type": "Car", "name": "Fiat 500", "rentalCompany": {"@type": "Organization", "name": "DriveNow"}}})),
    ["travel"], ["$seen"], ago(days=2, hours=20))
put("parcel", mail("Bol Shop <orders@shop.example>", ME, "Your order has shipped: noise-cancelling headphones", ago(hours=7),
                   "Your order 4021-7781 is on its way. Track it with ParcelGo: 3SBOL4021778.",
                   html=branded("Bol Shop", "#1d4ed8", "Your order is on its way",
                                [("Order", "4021-7781"), ("Item", "Noise-cancelling headphones"), ("Carrier", "ParcelGo"), ("Tracking", "3SBOL4021778"), ("Expected", f"{TODAY + timedelta(days=1):%A %d %B}")],
                                {"@context": "http://schema.org", "@type": "Order", "orderNumber": "4021-7781",
                                 "merchant": {"@type": "Organization", "name": "Bol Shop"},
                                 "orderDelivery": {"@type": "ParcelDelivery", "trackingNumber": "3SBOL4021778",
                                                   "trackingUrl": "https://track.parcelgo.example/3SBOL4021778",
                                                   "carrier": {"@type": "Organization", "name": "ParcelGo"},
                                                   "itemShipped": {"@type": "Product", "name": "Noise-cancelling headphones"},
                                                   "expectedArrivalFrom": f"{TODAY + timedelta(days=1)}T09:00:00+01:00",
                                                   "expectedArrivalUntil": f"{TODAY + timedelta(days=1)}T13:00:00+01:00",
                                                   "deliveryStatus": "http://schema.org/OrderInTransit"}})),
    ["inbox"], [], ago(hours=7))
put("parcel2", mail("CoffeeCo <orders@coffee.example>", ME, "Delivered: your CoffeeCo order", ago(days=5),
                    "Your parcel was delivered.",
                    html=branded("CoffeeCo", "#78350f", "Your beans have arrived",
                                 [("Order", "CC-18822"), ("Item", "Ethiopia Yirgacheffe, 1 kg"), ("Status", "Delivered")],
                                 {"@context": "http://schema.org", "@type": "ParcelDelivery", "trackingNumber": "PG77120934",
                                  "trackingUrl": "https://track.parcelgo.example/PG77120934", "carrier": {"@type": "Organization", "name": "ParcelGo"},
                                  "itemShipped": {"@type": "Product", "name": "Ethiopia Yirgacheffe, 1 kg"},
                                  "deliveryStatus": "http://schema.org/OrderDelivered"})),
    ["receipts"], ["$seen"], ago(days=5))

# A one-time code (new, so it shows in the list and the reader).
put("otp", mail("CloudHost <no-reply@cloudhost.example>", ME, "Your CloudHost sign-in code", ago(minutes=4),
                "Hi Alice,\n\nYour verification code is 482913.\n\nIt expires in 10 minutes. If you didn't try to sign in, you can ignore this mail.\n\nCloudHost\n"),
    ["inbox"], [], ago(minutes=4))

# Invoices (real PDFs): one recent for the collector, older ones for "collect earlier".
def invoice_mail(shop, sender, number, at, amount, colour, file):
    m = mail(f"{shop} <{sender}>", ME, f"Factuur {number} van {shop}", at,
             f"Beste Alice,\n\nIn de bijlage vind je factuur {number} van {amount}.\nWe schrijven het bedrag automatisch af.\n\nMet vriendelijke groet,\n{shop}\n",
             html=branded(shop, colour, f"Factuur {number}", [("Bedrag", amount), ("Datum", f"{at:%d-%m-%Y}"), ("Betaling", "Automatische incasso")]))
    m.add_attachment(pdf(f"{shop} - Factuur {number}", [f"Factuurnummer: {number}", f"Datum: {at:%d-%m-%Y}", "", "Klant: Alice Jansen, Tern Labs",
                                                         "", f"Totaal te betalen: {amount}", "", "Betaling via automatische incasso binnen 14 dagen."]),
                     maintype="application", subtype="pdf", filename=file)
    return m


for i, (shop, sender, colour) in enumerate([("CloudHost", "billing@cloudhost.example", "#4f46e5"), ("Energie Direct", "factuur@energiedirect.example", "#059669"),
                                             ("KPN Zakelijk", "facturen@telecom.example", "#0f172a")]):
    for month in range(3):
        at = ago(days=month * 30 + i * 3 + (0 if (i, month) == (0, 0) else 2), hours=3)
        if (i, month) == (0, 0):
            at = ago(hours=5)
        num = f"2026-{1100 - month * 37 - i * 11}"
        put(f"inv{i}{month}", invoice_mail(shop, sender, num, at, f"€ {random.randint(40, 380)},{random.randint(0, 99):02d}", colour, f"factuur-{num}.pdf"),
            ["inbox"] if month == 0 else ["receipts"], [] if month == 0 and i == 0 else ["$seen"], at)
m = mail("Studio Vorm <hello@studiovorm.example>", ME, "Invoice INV-20431 for the website redesign", ago(days=12),
         "Hi Alice,\n\nAttached is our invoice for the website redesign (phase 2).\n\nThanks!\nStudio Vorm\n")
m.add_attachment(pdf("Studio Vorm - Invoice INV-20431", ["Invoice INV-20431", "Website redesign, phase 2", "", "Design: 24 h", "Development: 36 h", "", "Total: EUR 6,480.00"]),
                 maintype="application", subtype="pdf", filename="INV-20431.pdf")
put("inv-studio", m, ["inbox"], ["$seen"], ago(days=12))

# Dates in mail + a signature with contact details (Eva has no job title or work phone yet).
put("eva-dates", mail("Eva Smit <eva.smit@northwind.example>", ME, "Proposal: next steps", ago(hours=2),
                      "Hi Alice,\n\nThanks for the proposal, the team likes it. Could we go through the details on Thursday at 14:00? "
                      "If that doesn't work, Friday 10 December from 10:00 to 11:30 is free too.\n\n"
                      "I'll bring Frank from finance.\n\nBest regards,\n\nEva Smit\nHead of Procurement | Northwind\nT +31 20 555 0142\nM +31 6 4123 8890\nnorthwind.example\n"),
    ["inbox"], [], ago(hours=2))

# Bills to pay (read from the PDF) and a subscription that renews.
due = TODAY + timedelta(days=5)
m = mail("Webhosting Pro <billing@webhostingpro.example>", ME, "Factuur 2026-0142", ago(days=2),
         "Beste klant,\n\nIn bijlage vind je je factuur voor december.\n\nMet vriendelijke groeten,\nWebhosting Pro\n")
m.add_attachment(pdf("Factuur 2026-0142", ["Webhosting Pro BV", "Factuurnummer: 2026-0142", f"Factuurdatum: {ago(days=2):%d/%m/%Y}",
                                           "Hosting Business, december: EUR 49,00", "Domeinnamen (3): EUR 36,00", "Subtotaal: EUR 85,00",
                                           "BTW 21%: EUR 17,85", "Totaal te betalen: EUR 102,85", f"Te betalen voor {due:%d/%m/%Y}",
                                           "op rekening BE71 0961 2345 6769", "met mededeling +++090/9337/55493+++"]),
                 maintype="application", subtype="pdf", filename="Factuur-2026-0142.pdf")
put("bill", m, ["inbox"], ["$seen"], ago(days=2))
renews = TODAY + timedelta(days=40)
put("renewal", mail("CloudHost <billing@cloudhost.example>", ME, "Your CloudHost Pro subscription", ago(days=20),
                    f"Hi Alice,\n\nThanks for being a CloudHost Pro customer. Your plan renews automatically on {renews:%d %B %Y}.\n"
                    "To cancel, give at least 30 days notice from your account page.\n\nThe CloudHost team\n"), ["inbox"], ["$seen"], ago(days=20))

# A form to fill in, sign and send back (the PDF viewer's Fill & sign).
m = mail("Northwind Procurement <procurement@northwind.example>", ME, "Please sign: supplier agreement", ago(hours=5),
         "Hi Alice,\n\nAttached is the supplier agreement. Could you fill in your details, sign it and send it back?\n\nThanks,\nEva\n")
m.add_attachment(pdf_form("Supplier agreement", [
    "Between Northwind BV and the supplier named below.",
    "1. The supplier delivers the services described in the order.",
    "2. Invoices are paid within 30 days.",
    "3. This agreement runs for one year and renews automatically.",
    "", "", "", "", "Signature of the supplier:"],
    [("Name", 60, 560, 220), ("Company", 320, 560, 220), ("Date", 60, 510, 120)],
    [("I sign as the company's representative", 60, 470), ("I sign with a power of attorney", 60, 450)]),
    maintype="application", subtype="pdf", filename="Supplier agreement.pdf")
put("sign-form", m, ["inbox"], [], ago(hours=5))

# Several questions and requests for the Reply coach.
COACH_BODY = ("Hi Alice,\n\nThe Northwind workshop is on. A few things before I book everything:\n\n"
              "Can you send me the agenda by Wednesday? Please confirm the room for 12 people at the Utrecht office. "
              "Do we need a projector, or is the screen there enough? Also, could you ask Frank whether finance joins in the afternoon?\n\n"
              "Thanks!\nLars\n")
put("coach", mail("Lars Hendriks <lars@tern.test>", ME, "Workshop with Northwind", ago(minutes=25), COACH_BODY), ["inbox"], [], ago(minutes=25))

# Mail to masked addresses (one passed on to a spammer).
put("masked1", mail("Bol Shop <news@shop.example>", "alice+bolshop@tern.test", "Black Friday: 30% off headphones", ago(hours=9),
                    "Only today: 30% off all headphones.", html=branded("Bol Shop", "#1d4ed8", "Black Friday deals", [("Headphones", "30% off"), ("Speakers", "20% off")]),
                    headers={"List-Unsubscribe": "<https://shop.example/unsub?u=1>", "List-Unsubscribe-Post": "List-Unsubscribe=One-Click"}),
    ["inbox"], ["$seen"], ago(hours=9))
put("masked2", mail("Mega Deals <win@megadeals.example>", "alice+cyclingclub@tern.test", "You've been selected for a free e-bike!", ago(hours=20),
                    "Click here to claim your free e-bike."), ["inbox"], [], ago(hours=20))

# A misleading link and a risky attachment.
put("phish", mail("Your Bank <security@mybank-alerts.example>", ME, "Action required: confirm your details", ago(hours=1),
                  "Please confirm your details at www.mybank.nl.",
                  html="<html><body style='font-family:Arial'><h2>Your Bank</h2><p>We noticed a sign-in from a new device. Please confirm your details within 24 hours:</p>"
                       "<p><a href='https://login.mybank-secure.example.ru/confirm'>www.mybank.nl/confirm</a></p><p>Kind regards,<br>Your Bank security team</p></body></html>"),
    ["inbox"], [], ago(hours=1))
m = mail("Accounts <accounts@invoices-portal.example>", ME, "Overdue payment - document attached", ago(hours=3), "Please see the attached document and pay today.\n")
m.add_attachment(b"MZ\x90\x00" + bytes(200), maintype="application", subtype="octet-stream", filename="invoice_2026.pdf.exe")
put("risky", m, ["inbox"], [], ago(hours=3))

# A designed newsletter with embedded pictures (renders fully without remote images).
def newsletter():
    m = EmailMessage()
    m["From"] = "The Weekly Byte <news@weeklybyte.example>"
    m["To"] = ME
    m["Subject"] = "The Weekly Byte #201: the quiet web is back"
    at = ago(hours=4)
    m["Date"] = format_datetime(at)
    m["Message-ID"] = make_msgid(domain="weeklybyte.example")
    m["List-Unsubscribe"] = "<https://weeklybyte.example/unsubscribe?u=alice>"
    m["List-Unsubscribe-Post"] = "List-Unsubscribe=One-Click"
    m["List-Id"] = "The Weekly Byte <weekly.weeklybyte.example>"
    m.set_content("The quiet web is back. Read online at https://weeklybyte.example/201")
    html = """<html><body style="margin:0;background:#eef2f7;font-family:Georgia,serif;color:#1f2937">
<table width="100%" cellpadding="0" cellspacing="0"><tr><td align="center" style="padding:24px">
<table width="600" cellpadding="0" cellspacing="0" style="background:#fff">
<tr><td style="padding:22px 32px;background:#0f766e;color:#fff;font-family:Helvetica,Arial;font-size:22px;font-weight:700">The Weekly Byte <span style="font-weight:400;opacity:.8">#201</span></td></tr>
<tr><td><img src="cid:hero" width="600" alt="Hills at dawn" style="display:block"></td></tr>
<tr><td style="padding:24px 32px"><h1 style="margin:0 0 10px;font-size:26px">The quiet web is back</h1>
<p style="line-height:1.6">Small sites, RSS and email newsletters are having a moment. We talked to five people who left the feeds behind.</p>
<p><a href="https://weeklybyte.example/201/quiet-web?utm_source=newsletter&utm_medium=email&utm_campaign=201" style="color:#0f766e">Read the story →</a></p></td></tr>
<tr><td style="padding:0 32px 24px"><table width="100%"><tr>
<td width="50%" valign="top" style="padding-right:10px"><img src="cid:a" width="260" style="display:block"><h3 style="margin:10px 0 4px">Self-hosting, five years in</h3><p style="font-size:14px">What broke, what didn't, and what we'd do again.</p></td>
<td width="50%" valign="top" style="padding-left:10px"><img src="cid:b" width="260" style="display:block"><h3 style="margin:10px 0 4px">JMAP explained</h3><p style="font-size:14px">Why the next mail protocol is just JSON over HTTP.</p></td>
</tr></table></td></tr>
<tr><td style="padding:16px 32px;background:#f8fafc;font-family:Helvetica,Arial;font-size:12px;color:#64748b">You're receiving this because you subscribed. <a href="https://weeklybyte.example/unsubscribe?u=alice">Unsubscribe</a>
<img src="https://click.mailtrack.example/open/201/alice.gif" width="1" height="1"></td></tr>
</table></td></tr></table></body></html>"""
    m.add_alternative(html, subtype="html")
    part = m.get_payload()[1]
    for cid, img in [("hero", landscape(600, 260, (40, 70, 120), (250, 180, 140), (40, 90, 70), (0.75, 0.55, 0.07), 1)),
                     ("a", landscape(260, 150, (30, 60, 110), (130, 180, 220), (60, 110, 60), (0.3, 0.3, 0.1), 2)),
                     ("b", landscape(260, 150, (90, 40, 110), (240, 140, 120), (70, 60, 90), (0.5, 0.6, 0.12), 3))]:
        part.add_related(img, maintype="image", subtype="png", cid=f"<{cid}>")
    return m, at


m, at = newsletter()
put("byte", m, ["inbox"], [], at)

# Robot notifications (the Notifications tab).
for i, (subj, body) in enumerate([("[tern/tern] CI failed on main: clippy", "Run #4412 failed: clippy found 2 warnings."),
                                  ("[tern/tern] Review requested: Faster thread list (#1288)", "Carol de Boer requested your review."),
                                  ("[tern/tern] Release v2.4.0 published", "A new release is available."),
                                  ("Your monthly storage report", "You use 61% of your storage."),
                                  ("Security alert: new sign-in from Firefox on Linux", "A new device signed in to your account.")]):
    at = ago(hours=6 + i * 13)
    sender = "GitForge <notifications@gitforge.example>" if i < 3 else "CloudHost <no-reply@cloudhost.example>"
    put(f"robot{i}", mail(sender, ME, subj, at, body + "\n", headers={"Auto-Submitted": "auto-generated"} if i >= 3 else {"List-Id": "tern/tern <tern.tern.gitforge.example>"}),
        ["inbox"], [] if i < 2 else ["$seen"], at)

# Photos for the gallery.
m = mail("Sophie Jansen <sophie@mail.example>", ME, "Photos from Texel", ago(hours=26),
         "Hoi Alice,\n\nA few photos from our weekend on Texel. The sunset on Saturday was unreal!\n\nXx Sophie\n")
texel = [landscape(960, 640, top, bottom, land, sun, 10 + i) for i, (top, bottom, land, sun) in enumerate([
    ((30, 60, 120), (250, 170, 120), (50, 90, 60), (0.7, 0.4, 0.07)),
    ((20, 40, 80), (240, 120, 90), (40, 60, 50), (0.3, 0.55, 0.09)),
    ((90, 150, 210), (210, 230, 245), (70, 130, 70), (0.8, 0.2, 0.06)),
    ((60, 40, 100), (250, 150, 110), (60, 50, 80), (0.5, 0.5, 0.08))])]
for i, png in enumerate(texel):
    m.add_attachment(png, maintype="image", subtype="png", filename=f"texel-{i + 1}.png")
put("photos", m, ["inbox"], ["$seen", "$label3"], ago(hours=26))

# Labels, reply later, VIP mail, a muted thread.
put("carol-vip", mail("Carol de Boer <carol@tern.test>", ME, "Launch checklist for Monday", ago(minutes=40),
                      "Hi Alice,\n\nI put the launch checklist in the shared folder. Can you take the release notes and the support macros?\n\nCarol\n"),
    ["inbox"], ["$label2", "$label4"], ago(minutes=40))
for key, who, subj, body, kw in [("rl1", "Frank Mulder <frank@northwind.example>", "Question about the API limits", "Hi Alice, what are the rate limits on the sync API? Our team is planning a bulk import.\n\nFrank", ["$replylater", "$label2"]),
                                 ("rl2", "Grace Lee <grace.lee@contoso.example>", "Speaker for our meetup?", "Would you like to give a talk on JMAP at our meetup in January?\n\nGrace", ["$replylater"]),
                                 ("rl3", "Tom Willems <tom.willems@mail.example>", "Weekend in the Ardennes", "We booked the cabin! Can you bring the board games?\n\nTom", ["$replylater", "$label3"])]:
    at = ago(days=1, hours=random.randint(1, 10))
    put(key, mail(who, ME, subj, at, body + "\n"), ["inbox"], ["$seen"] + kw, at)
muted_id = make_msgid(domain="tern.test")
for i in range(3):
    at = ago(days=4 - i)
    put(f"muted{i}", mail("Lars Hendriks <lars@tern.test>" if i % 2 == 0 else "Dave Peters <dave@tern.test>", ME, ("Re: " if i else "") + "Lunch order for Friday",
                          at, ["Who wants pizza on Friday?", "Me! Margherita please.", "Make it two."][i] + "\n", msgid=muted_id if i == 0 else None,
                          reply_to=[muted_id] if i else None), ["archive"], ["$seen", "$muted"], at)

# Follow-ups: one came back without a reply, one is still waiting.
fu = mail(ME, "Frank Mulder <frank@northwind.example>", "Quote for the migration project", ago(days=4),
          "Hi Frank,\n\nAttached is our quote for the migration project. Let me know if you have any questions.\n\nAlice\n")
fu.add_attachment(pdf("Quote - migration project", ["Quote Q-2026-118", "Mail migration to Stalwart, 3 phases", "", "Total: EUR 18,400.00"]),
                  maintype="application", subtype="pdf", filename="quote-migration.pdf")
put("followup", fu, ["sent", "inbox"], ["$seen", "$followup"], ago(days=4))
put("followup2", mail(ME, "Maria Rossi <maria.rossi@globex.example>", "Contract renewal Globex", ago(days=1),
                      "Hi Maria,\n\nHere's the renewal for next year, same terms as before.\n\nAlice\n"),
    ["sent"], ["$seen", f"$followup-{int((NOW + timedelta(days=2)).timestamp())}"], ago(days=1))

# Snoozed until tomorrow morning.
put("snoozed", mail("Noah de Vries <noah@globex.example>", ME, "Workshop slides", ago(days=2),
                    "Hi Alice, here are the slides from the workshop. Let's discuss them next week.\n\nNoah\n"),
    ["snoozed"], ["$seen", f"$snoozed-{int((NOW + timedelta(hours=18)).timestamp())}"], ago(days=2))

# Screener: first-time senders waiting.
for i, (who, subj) in enumerate([("Jordan Blake <jordan@startup-hub.example>", "Quick intro: partnership idea"),
                                 ("Recruiting at Vexa <talent@vexa.example>", "Exciting opportunity for you"),
                                 ("Priya Sharma <priya.sharma@uni.example>", "Research interview about email habits")]):
    at = ago(hours=5 + i * 7)
    put(f"screen{i}", mail(who, ME, subj, at, "Hi Alice,\n\nI hope you don't mind me reaching out.\n\nBest,\n" + who.split(" <")[0] + "\n"), ["screener"], [], at)

# Templates (server folder "Templates").
for name, html in [("Meeting follow-up", "<p>Hi,</p><p>Thanks for the meeting today. As agreed:</p><ul><li>…</li></ul><p>I'll send the next steps by Friday.</p>"),
                   ("Out for the day", "<p>Thanks for your mail! I'm out today and will reply tomorrow.</p>"),
                   ("Invoice reminder", "<p>Hi,</p><p>A friendly reminder that invoice {number} is due. Could you check the payment?</p><p>Thanks!</p>")]:
    t = EmailMessage()
    t["From"], t["To"], t["Subject"], t["Date"] = ME, ME, name, format_datetime(ago(days=30))
    t.set_content(html, subtype="html")
    put(f"tpl-{name}", t, ["templates"], ["$seen"], ago(days=30))

created = alice.import_all(items)
print(f"showcase: {len(created)} messages for alice@tern.test", file=sys.stderr)

# Scheduled mail (held on the server until tomorrow 08:30 UTC).
ident = alice.one("Identity/get", {})["list"][0]["id"]
scheduled = alice.role("scheduled", "Scheduled")
send_at = (NOW + timedelta(days=1)).replace(hour=8, minute=30)
alice.call([
    ("Email/set", {"create": {"d": {"mailboxIds": {A["drafts"]: True}, "keywords": {"$draft": True, "$seen": True},
                                    "from": [{"name": "Alice Jansen", "email": "alice@tern.test"}], "to": [{"name": "Bob Visser", "email": "bob@tern.test"}],
                                    "subject": "Happy birthday!", "textBody": [{"partId": "1", "type": "text/plain"}],
                                    "bodyValues": {"1": {"value": "Happy birthday Bob! Cake is on me today.\n\nAlice"}}}}}),
    ("EmailSubmission/set", {"create": {"s": {"identityId": ident, "emailId": "#d",
                                              "envelope": {"mailFrom": {"email": "alice@tern.test", "parameters": {"HOLDUNTIL": utc(send_at)}},
                                                           "rcptTo": [{"email": "bob@tern.test"}]}}},
                             "onSuccessUpdateEmail": {"#s": {f"mailboxIds/{A['drafts']}": None, f"mailboxIds/{scheduled}": True, "keywords/$draft": None}}}),
], strict=False)

# ---------------------------------------------------------------- filters (Tern's JSON + a script) and settings
rules = [
    {"name": "Receipts", "enabled": True, "any": True,
     "conditions": [{"field": "subject", "op": "contains", "value": "receipt"}, {"field": "from", "op": "contains", "value": "orders@"}],
     "actions": [{"type": "move", "mailboxId": A["receipts"], "mailboxName": "Receipts"}, {"type": "markRead"}]},
    {"name": "Boss is always important", "enabled": True, "any": False,
     "conditions": [{"field": "from", "op": "is", "value": "carol@tern.test"}], "actions": [{"type": "flag"}]},
    {"name": "Travel bookings", "enabled": True, "any": True,
     "conditions": [{"field": "subject", "op": "contains", "value": "booking"}, {"field": "subject", "op": "contains", "value": "e-ticket"}],
     "actions": [{"type": "move", "mailboxId": A["travel"], "mailboxName": "Travel"}]},
]
created_at = int((NOW - timedelta(days=60)).timestamp())
filters = {
    "rules": rules,
    "vacation": {"enabled": False, "fromDate": None, "toDate": None, "subject": "Out of office", "text": "I'm away until Monday and will reply when I'm back."},
    "extra": "",
    "screener": {"enabled": True, "allowed": ["northwind.example", "tern.test"], "blocked": ["win@megadeals.example"],
                 "mailboxId": A["screener"], "mailboxName": "Screener"},
    "masked": [{"tag": "bolshop", "note": "Bol Shop", "created": created_at, "blocked": False},
               {"tag": "cyclingclub", "note": "Cycling club sign-up", "created": created_at + 86400 * 9, "blocked": True},
               {"tag": "conference", "note": "FOSDEM registration", "created": created_at + 86400 * 30, "blocked": False}],
}
script = "# tern-filters: " + json.dumps(filters, separators=(",", ":")) + "\n" + "\n".join([
    'require ["fileinto", "imap4flags", "envelope", "subaddress"];',
    'if envelope :detail :is "to" "cyclingclub" { addflag "\\\\Seen"; fileinto "Trash"; stop; }',
    'if header :contains "from" "carol@tern.test" { addflag "\\\\Flagged"; }',
]) + "\n"
blob = alice.upload(script.encode(), "application/sieve")
alice.one("SieveScript/set", {"create": {"s": {"name": "tern", "blobId": blob}}, "onSuccessActivateScript": "#s"}, strict=False)


def put_file(client, folder_name, name, data, media):
    nodes = client.one("FileNode/query", {}, strict=False).get("ids", [])
    got = client.one("FileNode/get", {"ids": nodes, "properties": ["name", "parentId"]})["list"] if nodes else []
    parent = next((n["id"] for n in got if n["name"] == folder_name and not n.get("parentId")), None)
    if not parent:
        parent = client.one("FileNode/set", {"create": {"f": {"@type": "Directory", "name": folder_name, "parentId": None}}})["created"]["f"]["id"]
    old = [n["id"] for n in got if n["name"] == name and n.get("parentId") == parent]
    if old:
        client.one("FileNode/set", {"destroy": old}, strict=False)
    client.one("FileNode/set", {"create": {"n": {"@type": "File", "name": name, "parentId": parent,
                                                 "blobId": client.upload(data, media), "mediaType": media}}}, strict=False)


# The same pictures in Files, so the preview shows a photo.
for i, png in enumerate(texel):
    put_file(alice, "Photos", f"Texel {i + 1}.png", png, "image/png")

labels = [{"keyword": "$label1", "name": "Important", "color": "#e5484d"}, {"keyword": "$label2", "name": "Work", "color": "#f59e0b"},
          {"keyword": "$label3", "name": "Personal", "color": "#16a34a"}, {"keyword": "$label4", "name": "To Do", "color": "#2563eb"},
          {"keyword": "$label5", "name": "Later", "color": "#9333ea"}, {"keyword": "launch", "name": "Launch", "color": "#db2777"}]
settings = {
    "labels": labels, "vips": ["carol@tern.test", "eva.smit@northwind.example"],
    "savedSearches": [{"name": "Invoices", "query": "factuur OR invoice has:attachment", "account": None},
                      {"name": "From Northwind", "query": "from:northwind.example", "account": None},
                      {"name": "Unread with attachments", "query": "is:unread has:attachment", "account": None}],
    "worldClocks": ["America/New_York", "Europe/Lisbon", "Asia/Tokyo"], "briefing": "07:30",
    "invoices": {"enabled": True, "folder": "Invoices", "forwardTo": ""},
    "videoServer": "https://meet.jit.si",
}
now_ms = int(time.time() * 1000)
put_file(alice, ".tern", "settings.json", json.dumps({"app": "Tern", "format": 1, "updated": now_ms, "device": "showcase-seed", "settings": settings}).encode(), "application/json")

# Private notes on two conversations.
def thread(key):
    return created[key]["threadId"], created[key]["id"]


notes = {}
for key, text, subj in [("followup", "Called Frank on Tuesday: decision expected after their board meeting.", "Quote for the migration project"),
                        ("eva-dates", "Bring the revised pricing sheet. Frank cares about the support hours.", "Proposal: next steps")]:
    if key in created:
        t, e = thread(key)
        notes[t] = {"text": text, "updated": now_ms - random.randint(1, 50) * 3600_000, "subject": subj, "emailId": e}
put_file(alice, ".tern", "notes.json", json.dumps({"app": "Tern", "format": 1, "notes": notes}, indent=2).encode(), "application/json")

# Assign a label without a $: custom tag "launch".
if "carol-vip" in created:
    alice.one("Email/set", {"update": {created["carol-vip"]["id"]: {"keywords/launch": True}}}, strict=False)

# ---------------------------------------------------------------- contacts: titles, birthdays, duplicates, groups
book = alice.one("AddressBook/get", {})["list"][0]["id"]
cards = alice.one("ContactCard/get", {"properties": ["id", "uid", "name", "emails"]})["list"]
by_mail = {next(iter(c.get("emails", {}).values()), {}).get("address", ""): c for c in cards}
TITLES = {"carol@tern.test": "CTO", "bob@tern.test": "Engineering manager", "dave@tern.test": "Backend engineer",
          "grace.lee@contoso.example": "Community lead", "frank@northwind.example": "Finance director", "kim@tern.test": "Product designer"}
BIRTHDAYS = {"carol@tern.test": "--%02d-%02d" % ((TODAY + timedelta(days=2)).month, (TODAY + timedelta(days=2)).day),
             "bob@tern.test": (TODAY + timedelta(days=1)).strftime("1988-%m-%d"),
             "pieter.jansen@mail.example": "1959-12-02", "sophie@mail.example": "1994-07-21", "anna.jansen@mail.example": "1962-03-14"}
update = {}
for addr, c in by_mail.items():
    u = {}
    if addr in TITLES:
        u["titles"] = {"t1": {"@type": "Title", "kind": "title", "name": TITLES[addr]}}
    if addr in BIRTHDAYS:
        b = BIRTHDAYS[addr]
        date = {"@type": "PartialDate", "month": int(b[-5:-3]), "day": int(b[-2:])}
        if not b.startswith("--"):
            date["year"] = int(b[:4])
        u["anniversaries"] = {"b1": {"@type": "Anniversary", "kind": "birth", "date": date}}
    if u:
        update[c["id"]] = u
if update:
    alice.one("ContactCard/set", {"update": update}, strict=False)


def card(given, surname, emails=(), phones=(), org=None, photo_seed=None, **extra):
    v = {"@type": "Card", "version": "1.0", "addressBookIds": {book: True}, "kind": "individual",
         "name": {"components": [{"kind": "given", "value": given}] + ([{"kind": "surname", "value": surname}] if surname else []), "isOrdered": True},
         "emails": {f"e{i}": {"address": e} for i, e in enumerate(emails)},
         "phones": {f"p{i}": {"number": p, "features": {"mobile": True}} for i, p in enumerate(phones)}}
    if org:
        v["organizations"] = {"o1": {"name": org}}
    if photo_seed is not None:
        v["media"] = {"m1": {"kind": "photo", "uri": "data:image/png;base64," + base64.b64encode(avatar(photo_seed)).decode()}}
    v.update(extra)
    return v


new_cards = {
    # Duplicates of existing people (same address in another case / same phone / same name).
    "dup1": card("E.", "Smit", ["Eva.Smit@northwind.example"], ["+31 20 555 0199"], "Northwind"),
    "dup2": card("Jan", "Peeters", ["jan.peeters@fabrikam.example"], [], "Fabrikam"),
    "dup3": card("Jan", "Peeters", ["jpeeters@mail.example"], ["+32 470 12 34 56"]),
    "dup4": card("Hassan", "Amrani", ["h.amrani@gmail.example"], [], None, 5),
    # Groups.
}
members = {c["uid"]: True for a, c in by_mail.items() if a.endswith("@tern.test") and c.get("uid")}
new_cards["g1"] = {"@type": "Card", "version": "1.0", "addressBookIds": {book: True}, "kind": "group", "name": {"full": "Team Tern Labs"}, "members": members}
fam = {c["uid"]: True for a, c in by_mail.items() if a.endswith("@mail.example") and c.get("uid")}
new_cards["g2"] = {"@type": "Card", "version": "1.0", "addressBookIds": {book: True}, "kind": "group", "name": {"full": "Family & friends"}, "members": fam}
alice.one("ContactCard/set", {"create": new_cards}, strict=False)

# ---------------------------------------------------------------- calendar: video calls, today's agenda
cals = {c["name"]: c["id"] for c in alice.one("Calendar/get", {})["list"]}
work_cal = cals.get("Work") or next(iter(cals.values()))
personal = next(v for k, v in cals.items() if k != "Work")


def vcall(room):
    return {"virtualLocations": {"v1": {"@type": "VirtualLocation", "name": "Jitsi Meet", "uri": f"https://meet.jit.si/{room}",
                                        "features": {"video": True, "audio": True, "screen": True}}}}


local_now = datetime.now()
soon = (local_now + timedelta(minutes=8)).replace(second=0, microsecond=0)
ev = {
    "call-now": {"@type": "Event", "calendarIds": {work_cal: True}, "title": "Design sync: new onboarding", "start": soon.strftime("%Y-%m-%dT%H:%M:00"),
                 "timeZone": TZ, "duration": "PT30M", "description": "Walk through the new onboarding screens.\n\nJoin the video call: https://meet.jit.si/TernDesignSync",
                 **vcall("TernDesignSync")},
    "call-tomorrow": {"@type": "Event", "calendarIds": {work_cal: True}, "title": "Customer call: Northwind", "start": f"{day(1)}T11:00:00", "timeZone": TZ,
                      "duration": "PT45M", **vcall("TernNorthwindKickoff")},
    "zoom": {"@type": "Event", "calendarIds": {work_cal: True}, "title": "Webinar: Mail security in 2027", "start": f"{day(2)}T16:00:00", "timeZone": TZ,
             "duration": "PT1H", "locations": {"l1": {"@type": "Location", "name": "https://zoom.example/j/8812345"}},
             "description": "Join Zoom: https://us02web.zoom.us/j/88123456789"},
    "today-lunch": {"@type": "Event", "calendarIds": {personal: True}, "title": "Lunch with Sophie", "start": f"{day(0)}T12:30:00", "timeZone": TZ,
                    "duration": "PT1H", "locations": {"l1": {"@type": "Location", "name": "Café de Jaren"}}},
    "today-review": {"@type": "Event", "calendarIds": {work_cal: True}, "title": "Quarterly review", "start": f"{day(0)}T16:00:00", "timeZone": TZ,
                     "duration": "PT1H", "locations": {"l1": {"@type": "Location", "name": "Room Heron"}}},
    "lisbon": {"@type": "Event", "calendarIds": {personal: True}, "title": "Lisbon", "start": f"{hotel_in}T00:00:00", "duration": "P4D", "showWithoutTime": True},
}
alice.one("CalendarEvent/set", {"create": ev}, strict=False)

# ---------------------------------------------------------------- invitation with a video call (from bob)
if bob:
    bob_cal = bob.one("Calendar/get", {})["list"][0]["id"]
    bob.one("CalendarEvent/set", {"create": {"i": {
        "@type": "Event", "calendarIds": {bob_cal: True}, "title": "Roadmap review (video)", "start": f"{day(3)}T15:00:00", "timeZone": TZ,
        "duration": "PT1H", "description": "Let's review the roadmap for next quarter.", **vcall("TernRoadmapReview"),
        "replyTo": {"imip": "mailto:bob@tern.test"},
        "participants": {
            "p1": {"@type": "Participant", "name": "Bob Visser", "calendarAddress": "mailto:bob@tern.test", "roles": {"owner": True, "attendee": True}, "participationStatus": "accepted"},
            "p2": {"@type": "Participant", "name": "Alice Jansen", "calendarAddress": "mailto:alice@tern.test", "roles": {"attendee": True}, "participationStatus": "needs-action", "expectReply": True},
            "p3": {"@type": "Participant", "name": "Carol de Boer", "calendarAddress": "mailto:carol@tern.test", "roles": {"attendee": True}, "participationStatus": "accepted"},
        }}}, "sendSchedulingMessages": True}, strict=False)

# ---------------------------------------------------------------- team mailbox: support@tern.test
S = {"inbox": support.role("inbox", "Inbox")}
team_items, notes_todo = [], []
CUSTOMERS = [
    ("Lena Fischer <lena.fischer@kunde.example>", "Can't sign in after password reset",
     "Hello,\n\nsince I reset my password yesterday I can't sign in on my phone anymore. The desktop works fine.\n\nLena", "alice@tern.test",
     "Checked her account: app password was revoked with the reset. Sent instructions for a new one."),
    ("Marco Bianchi <marco@ristorante.example>", "Invoice address change",
     "Hi,\n\nplease send future invoices to accounts@ristorante.example instead.\n\nGrazie,\nMarco", "bob@tern.test",
     "Updated in billing. Waiting for finance to confirm before replying."),
    ("Ahmed Saleh <ahmed@logistics.example>", "Calendar invites arrive twice",
     "Hi team,\n\nevery invitation I send shows up twice for my colleagues. Is that a known issue?\n\nAhmed", "alice@tern.test", None),
    ("Julia Nowak <julia.nowak@design.example>", "Feature request: dark mode for printing", "Would it be possible to print messages in dark mode?\n\nJulia", None, None),
    ("Peter Hansen <peter@hansen-bygg.example>", "Storage almost full", "We're at 95% of our storage. How can we upgrade?\n\nPeter", "bob@tern.test", None),
    ("Sofia Costa <sofia.costa@escola.example>", "Thank you!", "Just wanted to say the migration went perfectly. Thanks to the whole team!\n\nSofia", None, None),
    ("Kenji Watanabe <kenji@studio.example>", "Shared folder permissions", "Can I give a colleague read-only access to one folder?\n\nKenji", None, None),
]
for i, (who, subj, body, assignee, note) in enumerate(CUSTOMERS):
    at = ago(hours=2 + i * 9)
    mid = make_msgid(domain=who.split("@")[1].rstrip(">"))
    kw = ["$seen"] if i > 2 else []
    if assignee:
        kw.append(f"$assigned:{assignee}")
    if i == 2:
        # Bob is writing a reply right now (team inbox collision warning; fresh for 30 minutes).
        kw.append(f"$tern-replying:{int(time.time())}:bob@tern.test")
    m = mail(who, "Tern Labs Support <support@tern.test>", subj, at, body + "\n", msgid=mid)
    team_items.append((f"c{i}", m, {S["inbox"]: True}, kw, at))
    if note:
        nat = at + timedelta(hours=1)
        n = mail(ME if assignee == "alice@tern.test" else "Bob Visser <bob@tern.test>", "Tern Labs Support <support@tern.test>", f"Note: {subj}", nat,
                 note + "\n", reply_to=[mid])
        team_items.append((f"n{i}", n, {S["inbox"]: True}, ["$seen", "$tern-note"] + ([f"$assigned:{assignee}"] if assignee else []), at - timedelta(seconds=1)))
support.import_all(team_items)
rights = {"mayReadItems": True, "mayAddItems": True, "mayRemoveItems": True, "maySetSeen": True, "maySetKeywords": True,
          "mayCreateChild": False, "mayRename": False, "mayDelete": False, "maySubmit": False}
share = {f"shareWith/{alice.account}": rights}
if bob:
    share[f"shareWith/{bob.account}"] = rights
support.one("Mailbox/set", {"update": {S["inbox"]: share}}, strict=False)

# ---------------------------------------------------------------- second own account: alice@jansen.test
H = {"inbox": home.role("inbox", "Inbox"), "sent": home.role("sent", "Sent"), "archive": home.role("archive", "Archive")}
H["family"] = home.folder("Family")
H["house"] = home.folder("House")
hitems = []
HOME_MAIL = [
    ("Anna Jansen <anna.jansen@mail.example>", "Kerstdiner bij ons?", "Hoi lieverd,\n\nKomen jullie met kerst bij ons eten? Papa wil weer gourmetten.\n\nDikke kus, mama", "family", 3),
    ("Pieter Jansen <pieter.jansen@mail.example>", "Foto's van de verbouwing", "De keuken is bijna klaar! Zaterdag komen de tegels.\n\nPa", "family", 30),
    ("Basisschool De Linde <info@delinde.example>", "Nieuwsbrief december", "Beste ouders,\n\nOp vrijdag 19 december is de kerstviering om 17:00 in de aula.\n\nTeam De Linde", "inbox", 20),
    ("Woningcorporatie Thuis <onderhoud@thuis.example>", "Afspraak onderhoud cv-ketel", "Beste mevrouw Jansen,\n\nDe monteur komt op dinsdag 9 december tussen 08:00 en 12:00.\n\nMet vriendelijke groet,\nWoningcorporatie Thuis", "house", 8),
    ("Tom Willems <tom.willems@mail.example>", "Squash dinsdag?", "Zin in squash dinsdag om 20:00? Ik reserveer een baan.\n\nTom", "inbox", 6),
    ("Yara Haddad <yara@mail.example>", "Boekenclub: volgende titel", "We lezen 'De Avond is Ongemak' voor januari!\n\nYara", "inbox", 50),
]
for i, (who, subj, body, box, hours) in enumerate(HOME_MAIL):
    at = ago(hours=hours)
    hitems.append((f"h{i}", mail(who, ME_HOME, subj, at, body + "\n"), {H[box]: True}, [] if hours < 24 else ["$seen"], at))
at = ago(hours=11)
m = mail("Energie Direct <factuur@energiedirect.example>", ME_HOME, "Je jaarafrekening 2026 staat klaar", at,
         "Beste Alice,\n\nJe jaarafrekening staat klaar. Je krijgt € 84,20 terug.\n\nEnergie Direct\n")
m.add_attachment(pdf("Energie Direct - Jaarafrekening 2026", ["Jaarafrekening 2026", "Stroom: 2.840 kWh", "Gas: 910 m3", "", "Terugbetaling: EUR 84,20"]),
                 maintype="application", subtype="pdf", filename="jaarafrekening-2026.pdf")
hitems.append(("energy", m, {H["house"]: True}, [], at))
at = ago(hours=30)
hitems.append(("hparcel", mail("Bloemenwinkel Flora <orders@flora.example>", ME_HOME, "Je bestelling is onderweg", at, "Je bloemen worden morgen bezorgd.",
                               html=branded("Flora", "#db2777", "Je bloemen zijn onderweg", [("Bestelling", "FL-2231"), ("Bezorging", f"{TODAY + timedelta(days=1):%A %d %B}")],
                                            {"@context": "http://schema.org", "@type": "ParcelDelivery", "trackingNumber": "FL2231NL",
                                             "trackingUrl": "https://track.parcelgo.example/FL2231NL", "carrier": {"@type": "Organization", "name": "ParcelGo"},
                                             "itemShipped": {"@type": "Product", "name": "Boeket 'Winterzon'"},
                                             "expectedArrivalFrom": f"{TODAY + timedelta(days=1)}T10:00:00+01:00", "deliveryStatus": "http://schema.org/OrderInTransit"})),
               {H["inbox"]: True}, ["$seen"], at))
for i in range(40):
    at = ago(days=random.randint(3, 300), hours=random.randint(0, 12))
    who = random.choice(HOME_MAIL)[0]
    hitems.append((f"old{i}", mail(who, ME_HOME, random.choice(["Zondag koffie?", "Even bijpraten", "Verjaardag oma", "Vakantiefoto's", "Recept appeltaart"]), at,
                                   "Hoi!\n\nLaten we snel afspreken.\n\nGroetjes\n"), {H[random.choice(["family", "archive", "inbox"])]: True}, ["$seen"], at))
    if random.random() < 0.4:
        r = at + timedelta(hours=random.randint(1, 20))
        if r < NOW:
            hitems.append((f"rep{i}", mail(ME_HOME, who, "Re: even bijpraten", r, "Goed idee, ik bel je!\n\nAlice\n"), {H["sent"]: True}, ["$seen"], r))
home.import_all(hitems)
hcal = home.one("Calendar/get", {})["list"]
if hcal:
    hc = hcal[0]["id"]
    home.one("Calendar/set", {"update": {hc: {"name": "Gezin", "color": "#db2777"}}}, strict=False)
    home.one("CalendarEvent/set", {"create": {
        "sq": {"@type": "Event", "calendarIds": {hc: True}, "title": "Squash met Tom", "start": f"{day(4)}T20:00:00", "timeZone": TZ, "duration": "PT1H"},
        "kv": {"@type": "Event", "calendarIds": {hc: True}, "title": "Kerstviering school", "start": f"{TODAY.year}-12-19T17:00:00", "timeZone": TZ, "duration": "PT2H"},
        "cv": {"@type": "Event", "calendarIds": {hc: True}, "title": "Monteur cv-ketel", "start": f"{day(5)}T08:00:00", "timeZone": TZ, "duration": "PT4H"},
        "zw": {"@type": "Event", "calendarIds": {hc: True}, "title": "Zwemles Noor", "start": f"{day(-14)}T09:30:00", "timeZone": TZ, "duration": "PT45M",
               "recurrenceRules": [{"@type": "RecurrenceRule", "frequency": "weekly"}]},
    }}, strict=False)
hbook = home.one("AddressBook/get", {})["list"][0]["id"]
home.one("ContactCard/set", {"create": {f"h{i}": {"@type": "Card", "version": "1.0", "addressBookIds": {hbook: True}, "kind": "individual",
                                                   "name": {"full": who.split(" <")[0]}, "emails": {"e": {"address": who.split("<")[1].rstrip(">")}},
                                                   "media": {"m": {"kind": "photo", "uri": "data:image/png;base64," + base64.b64encode(avatar(40 + i)).decode()}}}
                                        for i, (who, *_rest) in enumerate(HOME_MAIL[:2] + HOME_MAIL[4:])}}, strict=False)
put_file(home, "Huis", "Hypotheek 2026.pdf", pdf("Hypotheekoverzicht 2026", ["Restschuld: EUR 214.300", "Rente: 3,1%"]), "application/pdf")
put_file(home, "Foto's", "strand.png", landscape(960, 640, (40, 90, 160), (240, 200, 160), (200, 180, 130), (0.6, 0.3, 0.08), 77), "image/png")

admin_ids = {a["name"]: a["id"] for a in admin([["x:Account/get", {"ids": None}, "0"]])[0][1]["list"]}
admin([["x:Account/set", {"update": {admin_ids["alice.home"]: {"quotas": {"maxDiskQuota": 2 * 1024 * 1024 * 1024}}}}, "0"]])

print("showcase data ready: alice@tern.test, alice.home@jansen.test (alice-home-pw), support@tern.test (support-test-pw)", file=sys.stderr)
