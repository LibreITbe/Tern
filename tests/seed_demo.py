#!/usr/bin/env python3
"""Fill the local test Stalwart with a realistic amount of data for trying Tern by hand
(stdlib only; run after seed.sh, see scripts/demo.sh). NEVER point this at a real server.

alice@tern.test gets:
  - ~700 messages over 18 months in Inbox, Work (+ Clients), Newsletters, Receipts,
    Travel, Family, Archive, Sent, Drafts and Junk: conversations with replies, HTML
    newsletters (with remote images), attachments (PDF, PNG, CSV), flagged/unread mail,
    a read-receipt request
  - two mails over SMTP: a normal one and a spoofed "PayPal" one (sender check)
  - calendars "Personal" (default) and "Work": recurring meetings, all-day and multi-day
    events, birthdays, reminders; tasks (some done, some overdue)
  - an invitation from bob (Accept/Decline in the reader)
  - ~35 contacts, and files (folders, text files, images)
bob@tern.test shares a folder "Team announcements" and his calendar with alice.
"""

import base64
import json
import os
import random
import smtplib
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timedelta, timezone
from email.message import EmailMessage
from email.utils import format_datetime, make_msgid

BASE = os.environ.get("TERN_STALWART_URL", "http://127.0.0.1:18080")
if not BASE.startswith(("http://127.0.0.1", "http://localhost")):
    sys.exit("seed_demo.py only runs against a local test server")
BOB_PW = os.environ.get("BOB_APP_PASSWORD", "")

random.seed(7)
NOW = datetime.now(timezone.utc).replace(second=0, microsecond=0)
TODAY = NOW.date()

USING = [
    "urn:ietf:params:jmap:core",
    "urn:ietf:params:jmap:mail",
    "urn:ietf:params:jmap:calendars",
    "urn:ietf:params:jmap:contacts",
    "urn:ietf:params:jmap:filenode",
    "urn:ietf:params:jmap:mail:share",
    "urn:ietf:params:jmap:principals",
]


class Client:
    def __init__(self, user, password):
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
                if e.code == 429 and attempt < 7:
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


alice = Client("alice@tern.test", "alice-test-pw")
ME = ("Alice Jansen", "alice@tern.test")

# ---------------------------------------------------------------- people
PEOPLE = [
    ("Bob Visser", "bob@tern.test", "Tern Labs", "work"),
    ("Carol de Boer", "carol@tern.test", "Tern Labs", "work"),
    ("Dave Peters", "dave@tern.test", "Tern Labs", "work"),
    ("Eva Smit", "eva.smit@northwind.example", "Northwind", "work"),
    ("Frank Mulder", "frank@northwind.example", "Northwind", "work"),
    ("Grace Lee", "grace.lee@contoso.example", "Contoso", "work"),
    ("Hassan Amrani", "hassan@contoso.example", "Contoso", "work"),
    ("Ines Bakker", "ines@fabrikam.example", "Fabrikam", "work"),
    ("Jonas Weber", "jonas.weber@fabrikam.example", "Fabrikam", "work"),
    ("Kim Nguyen", "kim@tern.test", "Tern Labs", "work"),
    ("Lars Hendriks", "lars@tern.test", "Tern Labs", "work"),
    ("Maria Rossi", "maria.rossi@globex.example", "Globex", "work"),
    ("Noah de Vries", "noah@globex.example", "Globex", "work"),
    ("Olivia Brown", "olivia@initech.example", "Initech", "work"),
    ("Pieter Jansen", "pieter.jansen@mail.example", None, "home"),
    ("Anna Jansen", "anna.jansen@mail.example", None, "home"),
    ("Sophie Jansen", "sophie@mail.example", None, "home"),
    ("Tom Willems", "tom.willems@mail.example", None, "home"),
    ("Lisa van Dijk", "lisa.vandijk@mail.example", None, "home"),
    ("Ruben Koster", "ruben@mail.example", None, "home"),
    ("Yara Haddad", "yara@mail.example", None, "home"),
    ("Mehmet Yilmaz", "mehmet@initech.example", "Initech", "work"),
    ("Chen Wei", "chen.wei@contoso.example", "Contoso", "work"),
    ("Sara Lindqvist", "sara@northwind.example", "Northwind", "work"),
    ("Daan Meijer", "daan@tern.test", "Tern Labs", "work"),
]
WORK = [p for p in PEOPLE if p[3] == "work"]
HOME = [p for p in PEOPLE if p[3] == "home"]

PNG = base64.b64decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg=="
)


def png(w, h, rgb):
    """A small solid-colour PNG (zlib, stdlib)."""
    import struct
    import zlib

    raw = b"".join(b"\x00" + bytes(rgb) * w for _ in range(h))

    def chunk(kind, data):
        c = struct.pack(">I", len(data)) + kind + data
        return c + struct.pack(">I", zlib.crc32(kind + data) & 0xFFFFFFFF)

    return (
        b"\x89PNG\r\n\x1a\n"
        + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0))
        + chunk(b"IDAT", zlib.compress(raw))
        + chunk(b"IEND", b"")
    )


def pdf(title):
    """A real one-page PDF with the title, so the PDF viewer shows something."""
    t = title.encode("latin-1", "replace").decode("latin-1").replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")
    stream = f"BT /F1 20 Tf 60 770 Td ({t}) Tj ET".encode("latin-1")
    objs = [b"<< /Type /Catalog /Pages 2 0 R >>", b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>",
            b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
            b"<< /Length %d >>\nstream\n" % len(stream) + stream + b"\nendstream"]
    out, offsets = b"%PDF-1.4\n", []
    for i, o in enumerate(objs):
        offsets.append(len(out))
        out += b"%d 0 obj\n" % (i + 1) + o + b"\nendobj\n"
    xref = len(out)
    out += b"xref\n0 %d\n0000000000 65535 f \n" % (len(objs) + 1) + b"".join(b"%010d 00000 n \n" % o for o in offsets)
    return out + b"trailer\n<< /Size %d /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n" % (len(objs) + 1, xref)


def addr(p):
    return f"{p[0]} <{p[1]}>"


# ---------------------------------------------------------------- folders
boxes = alice.one("Mailbox/get", {"properties": ["name", "role", "parentId"]})["list"]
role = {m["role"]: m["id"] for m in boxes if m.get("role")}
by_name = {m["name"]: m["id"] for m in boxes}
create = {
    "work": {"name": "Work"},
    "clients": {"name": "Clients", "parentId": "#work"},
    "news": {"name": "Newsletters"},
    "receipts": {"name": "Receipts"},
    "travel": {"name": "Travel"},
    "family": {"name": "Family"},
}
if "archive" not in role:
    create["archive"] = {"name": "Archive", "role": "archive"}
made = alice.one("Mailbox/set", {"create": create})["created"]
F = {k: v["id"] for k, v in made.items()}
F["archive"] = role.get("archive") or F["archive"]
F.update(inbox=role["inbox"], sent=role["sent"], drafts=role["drafts"], junk=role["junk"])
F["projects"] = by_name["Projects"]

# ---------------------------------------------------------------- mail
messages = []  # (EmailMessage, [mailbox keys], [keywords], received datetime)


def when(days_ago, hour=None):
    h = hour if hour is not None else random.randint(7, 21)
    t = NOW - timedelta(days=days_ago)
    t = t.replace(hour=h, minute=random.randint(0, 59))
    return min(t, NOW - timedelta(minutes=random.randint(2, 50)))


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


def add(m, folders, keywords, at):
    messages.append((m, folders, keywords, at))


def seen(at, unread_chance=0.0):
    recent = (NOW - at).days < 3
    return [] if (recent and random.random() < 0.6) or random.random() < unread_chance else ["$seen"]


TOPICS = [
    ("Q{q} roadmap review", "Can we go through the roadmap for Q{q}? I added comments on the priorities and the open questions about staffing."),
    ("Budget for {thing}", "Finance asked for the numbers on {thing} by Friday. I put a first draft in the shared sheet; could you check the totals?"),
    ("Release {ver} notes", "Draft release notes for {ver} are ready. Highlights: faster sync, the new search syntax and a pile of bug fixes."),
    ("Design review: {thing}", "Mock-ups for {thing} are attached. Main question: do we keep the sidebar collapsible on small screens?"),
    ("Contract renewal {client}", "The contract with {client} runs out at the end of next month. They asked for a 12-month renewal at the same rate."),
    ("Incident report {date}", "Short summary: the sync service was degraded for 25 minutes. Root cause was an expired certificate on the proxy."),
    ("Hiring: {role}", "We have three candidates for the {role} position. Interviews next week, can you join one of them?"),
    ("Workshop with {client}", "{client} would like a half-day workshop on the migration. Proposed dates are in the doc."),
    ("Quick question about {thing}", "Do you remember why we decided against caching {thing} locally? I can't find the discussion."),
    ("Offsite planning", "We're thinking of Utrecht again for the offsite. Any dietary requirements or dates that don't work?"),
    ("Security audit follow-up", "The auditors closed 11 of the 14 findings. The remaining three need a decision from us this sprint."),
    ("Invoice {num}", "Attached is invoice {num} for last month's work. Payment term is 30 days."),
]
THINGS = ["the mobile app", "search", "attachments", "the onboarding flow", "push notifications", "the calendar", "offline mode", "the new dashboard"]
CLIENTS = ["Northwind", "Contoso", "Fabrikam", "Globex", "Initech"]
ROLES = ["backend engineer", "designer", "support lead", "QA engineer"]
REPLIES = [
    "Thanks, looks good to me.",
    "I'll have a look this afternoon.",
    "Agreed. Let's discuss it in the next standup.",
    "Can we push this to next week? I'm swamped.",
    "Good catch, I've updated the document.",
    "Sounds good. I'll send the invite.",
    "I have a few concerns, mostly about the timeline. Can we talk tomorrow?",
    "Done! Let me know if anything else is missing.",
    "+1 from me.",
    "Not sure about this one; Carol knows more about it.",
]


def fill(text):
    return text.format(
        q=random.randint(1, 4), thing=random.choice(THINGS), ver=f"2.{random.randint(1, 9)}",
        client=random.choice(CLIENTS), date=(TODAY - timedelta(days=random.randint(1, 90))).isoformat(),
        role=random.choice(ROLES), num=f"INV-{random.randint(1000, 9999)}",
    )


# Work conversations (some with replies from alice in Sent).
for _ in range(170):
    days = int(random.triangular(0, 540, 5))
    subject, body = random.choice(TOPICS)
    subject, body = fill(subject), fill(body)
    starter = random.choice(WORK)
    at = when(days)
    folder = random.choices(["inbox", "work", "clients", "projects", "archive"], [5, 4, 2, 1, 3])[0]
    if starter[2] in ("Tern Labs",) and folder == "clients":
        folder = "work"
    cc = [addr(p) for p in random.sample(WORK, random.randint(0, 2)) if p != starter]
    first = mail(addr(starter), addr(ME), subject, at, f"Hi Alice,\n\n{body}\n\nBest,\n{starter[0].split()[0]}\n", cc=cc)
    att = random.random()
    if att < 0.15:
        first.add_attachment(pdf(subject), maintype="application", subtype="pdf", filename=f"{subject[:30].strip()}.pdf")
    elif att < 0.22:
        first.add_attachment(png(320, 200, (random.randint(0, 255), 120, 200)), maintype="image", subtype="png", filename="mockup.png")
    elif att < 0.27:
        first.add_attachment(b"month,amount\njan,1200\nfeb,1350\nmar,990\n", maintype="text", subtype="csv", filename="numbers.csv")
    kw = seen(at)
    if random.random() < 0.08:
        kw.append("$flagged")
    add(first, [folder], kw, at)
    chain = [first["Message-ID"]]
    t = at
    for n in range(random.choices([0, 1, 2, 3, 5], [4, 3, 2, 1, 1])[0]):
        t = t + timedelta(minutes=random.randint(10, 60 * 20))
        if t >= NOW:
            break
        mine = n % 2 == 0
        who = ME if mine else random.choice([starter] + WORK[:4])
        r = mail(addr(who), addr(starter if mine else ME), "Re: " + subject, t,
                 f"{random.choice(REPLIES)}\n\n{who[0].split()[0]}\n\n> {body}\n", reply_to=chain)
        add(r, ["sent"] if mine else [folder], ["$seen"] if mine else seen(t), t)
        chain.append(r["Message-ID"])

# Family and friends.
FAMILY = [
    ("Sunday dinner?", "Are you coming on Sunday? Dad is making lasagne."),
    ("Photos from the weekend", "Here are a few photos from the beach!"),
    ("Birthday present for mum", "Any ideas? I was thinking of a pottery class."),
    ("Holiday plans", "We're looking at Portugal in May. Interested?"),
    ("Moving boxes", "Do you still have those moving boxes? We need them next month."),
    ("Recipe", "As promised, the recipe for the apple pie: 6 apples, cinnamon, lots of butter."),
    ("Board game night", "Friday at our place, bring snacks!"),
]
for _ in range(60):
    subject, body = random.choice(FAMILY)
    p = random.choice(HOME)
    at = when(int(random.triangular(0, 540, 20)))
    m = mail(addr(p), addr(ME), subject, at, f"Hoi Alice,\n\n{body}\n\nXx {p[0].split()[0]}\n")
    if "Photos" in subject:
        for i in range(3):
            m.add_attachment(png(400, 300, (random.randint(50, 250), random.randint(50, 250), 180)), maintype="image", subtype="png", filename=f"beach-{i + 1}.png")
    add(m, [random.choice(["inbox", "family", "family"])], seen(at), at)
    if random.random() < 0.5:
        t = at + timedelta(hours=random.randint(1, 30))
        if t < NOW:
            add(mail(addr(ME), addr(p), "Re: " + subject, t, "Leuk! Ik ben erbij.\n\nAlice\n", reply_to=[m["Message-ID"]]), ["sent"], ["$seen"], t)

# Newsletters (HTML, remote images: blocked by default).
NEWS = [
    ("The Weekly Byte", "news@weeklybyte.example", "#0f766e"),
    ("Cycling Monthly", "hello@cycling.example", "#b45309"),
    ("Open Source Digest", "digest@oss.example", "#4338ca"),
    ("City Museum", "events@museum.example", "#9d174d"),
]
for i in range(150):
    name, sender, colour = NEWS[i % len(NEWS)]
    at = when(int(i * 3.5) + random.randint(0, 2), hour=7)
    issue = 200 - i
    html = f"""<html><body style="margin:0;background:#f4f4f5;font-family:Helvetica,Arial,sans-serif">
<table width="100%" cellpadding="0" cellspacing="0"><tr><td align="center">
<table width="600" cellpadding="24" style="background:#ffffff">
<tr><td style="background:{colour};color:#fff"><h1 style="margin:0">{name}</h1><p style="margin:4px 0 0">Issue #{issue}</p></td></tr>
<tr><td><img src="https://cdn.{sender.split('@')[1]}/hero-{issue}.jpg" width="552" alt="Hero image">
<h2>This week's highlights</h2>
<p>Lorem ipsum dolor sit amet, consectetur adipiscing elit. Integer posuere erat a ante venenatis dapibus.</p>
<ul><li><a href="https://{sender.split('@')[1]}/a/{issue}-1">Story one</a></li>
<li><a href="https://{sender.split('@')[1]}/a/{issue}-2">Story two</a></li>
<li><a href="https://{sender.split('@')[1]}/a/{issue}-3">Story three</a></li></ul>
<p style="color:#71717a;font-size:12px">You get this because you subscribed. <a href="https://{sender.split('@')[1]}/unsubscribe">Unsubscribe</a></p>
<img src="https://track.{sender.split('@')[1]}/open.gif?u=alice" width="1" height="1">
</td></tr></table></td></tr></table></body></html>"""
    m = mail(f"{name} <{sender}>", addr(ME), f"{name} #{issue}: this week's highlights", at,
             "This week's highlights. View in your browser.", html=html, headers={"List-Unsubscribe": f"<https://{sender.split('@')[1]}/unsubscribe>"})
    add(m, ["news"] if i % 5 else ["inbox"], [] if i < 6 else ["$seen"], at)

# Receipts and travel.
SHOPS = [("Bol Shop", "orders@shop.example"), ("CoffeeCo", "receipts@coffee.example"), ("Rail NL", "tickets@rail.example"), ("CloudHost", "billing@cloudhost.example")]
for i in range(70):
    shop, sender = random.choice(SHOPS)
    at = when(int(random.uniform(0, 540)))
    amount = f"€{random.randint(5, 400)},{random.randint(0, 99):02d}"
    html = f"<html><body><h2>{shop}</h2><p>Thank you for your order.</p><table border='1' cellpadding='6'><tr><th>Item</th><th>Price</th></tr><tr><td>Order #{random.randint(10000, 99999)}</td><td>{amount}</td></tr></table></body></html>"
    m = mail(f"{shop} <{sender}>", addr(ME), f"Your {shop} receipt ({amount})", at, f"Thank you for your order. Total {amount}.", html=html)
    m.add_attachment(pdf(f"{shop} receipt"), maintype="application", subtype="pdf", filename=f"receipt-{at:%Y%m%d}.pdf")
    add(m, ["receipts"], ["$seen"], at)
for i, (place, days) in enumerate([("Lisbon", 40), ("Berlin", 150), ("Copenhagen", 260), ("Rome", 400), ("Vienna", -20)]):
    at = when(abs(days) + 30 if days > 0 else 10)
    m = mail("Rail NL <tickets@rail.example>", addr(ME), f"Your trip to {place}: booking confirmed", at,
             f"Booking reference TRN{random.randint(100000, 999999)}.\nDeparture {(TODAY - timedelta(days=days)).isoformat()} 08:12 from Amsterdam Centraal.\n")
    m.add_attachment(pdf(f"Ticket {place}"), maintype="application", subtype="pdf", filename=f"ticket-{place.lower()}.pdf")
    add(m, ["travel"], ["$seen", "$flagged"] if days < 0 else ["$seen"], at)

# Junk.
for i in range(15):
    at = when(random.randint(0, 60))
    add(mail(f"Prize Department <winner{i}@lottery.example>", addr(ME), random.choice(["You have WON!!!", "Claim your reward now", "Urgent: account verification", "Cheap watches"]), at,
             "Click here to claim your prize."), ["junk"], [], at)

# Drafts.
for subject, to, body in [("Proposal for Northwind", WORK[3], "Hi Eva,\n\nfollowing up on our call, here is the outline:\n\n1. Discovery\n2. "),
                          ("Re: Holiday plans", HOME[0], "Portugal sounds great, but May is")]:
    at = NOW - timedelta(hours=random.randint(2, 40))
    add(mail(addr(ME), addr(to), subject, at, body), ["drafts"], ["$seen", "$draft"], at)

# A message asking for a read receipt, and one the unread/flagged views show on top.
at = NOW - timedelta(minutes=35)
add(mail(addr(WORK[5]), addr(ME), "Please confirm you received the NDA", at,
         "Hi Alice,\n\nplease confirm you got the NDA. Signed copy attached.\n\nGrace\n",
         headers={"Disposition-Notification-To": addr(WORK[5])}), ["inbox"], [], at)
at = NOW - timedelta(minutes=12)
add(mail(addr(PEOPLE[1]), addr(ME), "Can you review my PR before 3pm?", at, "It's the one fixing the paging cursor. Should be quick.\n\nCarol\n"), ["inbox"], ["$flagged"], at)


# A conversation that branches (several answers to one message): the reader's reply tree.
def branching_thread():
    root_at = NOW - timedelta(hours=26)
    root = mail(addr(PEOPLE[1]), addr(ME), "Team offsite: venue options", root_at,
                "Hi all,\n\nthree options for the offsite: Utrecht, Zwolle or a boat on the IJ. Preferences?\n\nCarol\n",
                cc=[addr(PEOPLE[2]), addr(PEOPLE[9]), addr(PEOPLE[10])])
    out = [(root, ["inbox"], ["$seen"], root_at)]

    def answer(to_msg, chain, who, text, hours, folder="inbox", seen=True):
        at = root_at + timedelta(hours=hours)
        m = mail(addr(who), addr(ME) if who != ME else addr(PEOPLE[1]), "Re: Team offsite: venue options", at,
                 f"{text}\n\n{who[0].split()[0]}\n", reply_to=chain + [to_msg["Message-ID"]])
        out.append((m, ["sent"] if who == ME else [folder], ["$seen"] if seen or who == ME else [], at))
        return m, chain + [to_msg["Message-ID"]]

    dave, c1 = answer(root, [], PEOPLE[2], "Utrecht, easy by train for everyone.", 1)
    kim, c2 = answer(root, [], PEOPLE[9], "The boat sounds amazing!", 2)
    mine, c3 = answer(root, [], ME, "Zwolle has that nice venue by the river.", 3)
    lars, c4 = answer(kim, c2, PEOPLE[10], "A boat in February? It'll be freezing.", 5)
    answer(lars, c4, PEOPLE[9], "Heated cabin, I checked :)", 6, seen=False)
    answer(dave, c1, PEOPLE[1], "Utrecht it is unless someone objects by Friday.", 8, seen=False)
    return out

messages.extend(branching_thread())
messages.sort(key=lambda x: x[3])
print(f"importing {len(messages)} messages…", file=sys.stderr)
batch = {}
for i, (m, folders, keywords, at) in enumerate(messages):
    blob = alice.upload(m.as_bytes(), "message/rfc822")
    batch[f"m{i}"] = {
        "blobId": blob,
        "mailboxIds": {F[f]: True for f in folders},
        "keywords": {k: True for k in keywords},
        "receivedAt": at.strftime("%Y-%m-%dT%H:%M:%SZ"),
    }
    if len(batch) == 50 or i == len(messages) - 1:
        alice.one("Email/import", {"emails": batch})
        batch = {}

# Over SMTP, as another server would deliver it (sender check).
def smtp(sender, msg):
    try:
        with smtplib.SMTP("127.0.0.1", 12525, local_hostname="mx.example.net", timeout=20) as s:
            s.sendmail(sender, ["alice@tern.test"], msg.as_bytes())
    except Exception as e:  # not essential for the demo
        print(f"  warning: SMTP delivery failed: {e}", file=sys.stderr)


smtp("hello@weeklybyte.example", mail("The Weekly Byte <hello@weeklybyte.example>", addr(ME), "Welcome to The Weekly Byte", NOW - timedelta(minutes=50), "Thanks for subscribing!\n"))
smtp("service@paypal.com", mail("PayPal <service@paypal.com>", addr(ME), "Your account has been limited", NOW - timedelta(minutes=5),
                                "We noticed unusual activity. Log in at http://paypa1-secure.example to restore access.\n",
                                headers={"Authentication-Results": "mx.paypal.com; dkim=pass header.d=paypal.com; spf=pass smtp.mailfrom=paypal.com; dmarc=pass header.from=paypal.com"}))

# ---------------------------------------------------------------- contacts
books = alice.one("AddressBook/get", {})["list"]
book = books[0]["id"]
cards = {}
for i, (name, email, org, ctx) in enumerate(PEOPLE):
    given, _, surname = name.partition(" ")
    card = {
        "@type": "Card", "version": "1.0", "addressBookIds": {book: True}, "kind": "individual",
        "name": {"components": [{"kind": "given", "value": given}, {"kind": "surname", "value": surname}], "isOrdered": True},
        "emails": {"e1": {"address": email, "contexts": {"work" if ctx == "work" else "private": True}, "pref": 1}},
        "phones": {"p1": {"number": f"+31 6 {random.randint(10000000, 99999999)}", "features": {"mobile": True}}},
    }
    if org:
        card["organizations"] = {"o1": {"name": org}}
    if i % 4 == 0:
        card["notes"] = {"n1": {"note": "Met at the conference in Utrecht."}}
    if i % 3 == 0:
        colour = (random.randint(40, 220), random.randint(40, 220), random.randint(40, 220))
        card["media"] = {"m1": {"kind": "photo", "uri": "data:image/png;base64," + base64.b64encode(png(64, 64, colour)).decode()}}
    cards[f"c{i}"] = card
alice.one("ContactCard/set", {"create": cards}, strict=False)

# ---------------------------------------------------------------- calendar
cals = alice.one("Calendar/get", {})["list"]
personal = cals[0]["id"]
work_cal = alice.one("Calendar/set", {"create": {"w": {"name": "Work", "color": "#2563eb"}}})["created"]["w"]["id"]
TZ = "Europe/Amsterdam"


def day(offset):
    return (TODAY + timedelta(days=offset)).isoformat()


def monday(offset_weeks=0):
    return TODAY - timedelta(days=TODAY.weekday()) + timedelta(weeks=offset_weeks)


events = {}


def event(cal, title, start, duration, tz=TZ, all_day=False, **extra):
    v = {"@type": "Event", "calendarIds": {cal: True}, "title": title, "start": start,
         "duration": duration, "showWithoutTime": all_day}
    if not all_day:
        v["timeZone"] = tz
    v.update(extra)
    events[f"e{len(events)}"] = v


loc = lambda n: {"locations": {"l1": {"@type": "Location", "name": n}}}
alert = lambda m: {"alerts": {"a1": {"@type": "Alert", "trigger": {"@type": "OffsetTrigger", "offset": f"-PT{m}M"}}}}
start_m = monday(-10)
event(work_cal, "Daily standup", f"{start_m}T09:30:00", "PT15M",
      recurrenceRules=[{"@type": "RecurrenceRule", "frequency": "weekly", "byDay": [{"@type": "NDay", "day": d} for d in ["mo", "tu", "we", "th", "fr"]]}],
      **loc("Room Kestrel / video call"), **alert(5))
event(work_cal, "1:1 with Bob", f"{monday(-8) + timedelta(days=1)}T14:00:00", "PT30M",
      recurrenceRules=[{"@type": "RecurrenceRule", "frequency": "weekly", "interval": 2}], description="Career, current work, blockers.")
event(work_cal, "Sprint review", f"{monday(-12) + timedelta(days=4)}T15:00:00", "PT1H",
      recurrenceRules=[{"@type": "RecurrenceRule", "frequency": "weekly", "interval": 2}], **loc("Main hall"))
event(work_cal, "Monthly all-hands", f"{(TODAY.replace(day=1) - timedelta(days=95)).replace(day=3)}T16:00:00", "PT1H",
      recurrenceRules=[{"@type": "RecurrenceRule", "frequency": "monthly", "byMonthDay": [3]}])
event(personal, "Gym", f"{monday(-6) + timedelta(days=2)}T18:30:00", "PT1H30M",
      recurrenceRules=[{"@type": "RecurrenceRule", "frequency": "weekly", "byDay": [{"@type": "NDay", "day": "mo"}, {"@type": "NDay", "day": "we"}]}], freeBusyStatus="busy")
for name, month, dom in [("Mum's birthday", 3, 14), ("Pieter's birthday", 12, 2), ("Sophie's birthday", 7, 21), ("Wedding anniversary", 9, 9)]:
    event(personal, name, f"{TODAY.year - 1}-{month:02d}-{dom:02d}T00:00:00", "P1D", all_day=True,
          recurrenceRules=[{"@type": "RecurrenceRule", "frequency": "yearly"}], freeBusyStatus="free")
event(personal, "Trip to Vienna", f"{day(20)}T00:00:00", "P4D", all_day=True, **loc("Vienna"))
event(personal, "Lisbon", f"{day(-40)}T00:00:00", "P5D", all_day=True)
event(work_cal, "Conference: FOSDEM", f"{day(66)}T00:00:00", "P2D", all_day=True, **loc("Brussels"))
event(personal, "Christmas", f"{TODAY.year}-12-25T00:00:00", "P2D", all_day=True, freeBusyStatus="free")
event(personal, "Dentist", f"{day(3)}T08:15:00", "PT45M", **loc("Tandartspraktijk Centrum"), **alert(60))
event(personal, "Dinner with Tom & Lisa", f"{day(1)}T19:00:00", "PT2H30M", **loc("Restaurant De Kas"))
event(personal, "Haircut", f"{day(9)}T10:00:00", "PT30M")
event(work_cal, "Flight to Vienna", f"{day(20)}T07:05:00", "PT1H50M", **loc("Schiphol"), description="KL1841, seat 14C")
TITLES = ["Client call: {c}", "Workshop prep", "Design sync", "Interview: {r}", "Budget meeting", "Lunch with {p}", "Architecture review", "Demo for {c}", "Retro", "Focus time"]
for i in range(70):
    off = random.randint(-60, 90)
    d = TODAY + timedelta(days=off)
    if d.weekday() >= 5:
        continue
    title = random.choice(TITLES).format(c=random.choice(CLIENTS), r=random.choice(ROLES), p=random.choice(WORK)[0].split()[0])
    h = random.choice([10, 11, 13, 14, 15, 16])
    m = random.choice(["00", "30"])
    extra = loc(random.choice(["Room Kestrel", "Room Heron", "Video call", "Café Fort"])) if random.random() < 0.6 else {}
    event(work_cal, title, f"{d}T{h:02d}:{m}:00", random.choice(["PT30M", "PT45M", "PT1H", "PT1H30M"]), **extra)
# Same-time events (overlap layout) and one in another time zone.
event(work_cal, "Call with New York office", f"{day(2)}T10:00:00", "PT1H", tz="America/New_York")
event(work_cal, "Overlap A", f"{day(4)}T13:00:00", "PT1H")
event(work_cal, "Overlap B", f"{day(4)}T13:30:00", "PT1H")
# Tasks.
for title, due, done in [("Send expense report", day(-3), False), ("Review Carol's PR", day(0), False), ("Book hotel in Vienna", day(5), False),
                         ("Renew passport", day(30), False), ("Prepare FOSDEM talk", day(55), False), ("Buy present for Pieter", day(4), False),
                         ("Pay electricity bill", day(-10), True), ("Update CV", None, False), ("Clean up shared drive", None, True)]:
    t = {"@type": "Task", "calendarIds": {personal if "Pieter" in title or "passport" in title else work_cal: True}, "title": title}
    if due:
        t.update(due=f"{due}T17:00:00", timeZone=TZ)
    if done:
        t["progress"] = "completed"
    events[f"t{len(events)}"] = t
alice.one("CalendarEvent/set", {"create": events}, strict=False)

# ---------------------------------------------------------------- files
def node(name, parent, kind="Directory", data=None, media=None):
    v = {"@type": kind, "name": name, "parentId": parent}
    if data is not None:
        v.update(blobId=alice.upload(data, media), mediaType=media)
    return alice.one("FileNode/set", {"create": {"n": v}}, strict=False).get("created", {}).get("n", {}).get("id")


docs = node("Documents", None)
photos = node("Photos", None)
proj = node("Projects", None)
node("2026", photos)
node("Notes.txt", None, "File", b"Things to remember:\n- water the plants\n- call the bank\n", "text/plain")
if docs:
    node("Meeting notes.md", docs, "File", b"# Meeting notes\n\n- Roadmap agreed\n- Next review in two weeks\n", "text/markdown")
    node("Budget 2027.csv", docs, "File", b"item,amount\nhosting,4800\ntravel,3200\ntraining,1500\n", "text/csv")
    node("Contract.pdf", docs, "File", pdf("Contract"), "application/pdf")
    node("Archive", docs)
if photos:
    for i, c in enumerate([(220, 120, 60), (60, 140, 220), (90, 200, 120), (200, 80, 160)]):
        node(f"photo-{i + 1}.png", photos, "File", png(480, 320, c), "image/png")
if proj:
    for p in ["Tern", "Website", "Migration"]:
        sub = node(p, proj)
        if sub:
            node("README.txt", sub, "File", f"{p}: overview and status.\n".encode(), "text/plain")

# ---------------------------------------------------------------- bob: invitation + shares
if BOB_PW:
    bob = Client("bob@tern.test", BOB_PW)
    bob_cal = bob.one("Calendar/get", {})["list"][0]["id"]
    invite = {
        "@type": "Event", "calendarIds": {bob_cal: True}, "title": "Planning session Q1",
        "start": f"{day(6)}T11:00:00", "timeZone": TZ, "duration": "PT1H30M",
        "description": "Let's plan Q1 together. Agenda to follow.", **loc("Room Heron"),
        "replyTo": {"imip": "mailto:bob@tern.test"},
        "participants": {
            "p1": {"@type": "Participant", "name": "Bob Visser", "calendarAddress": "mailto:bob@tern.test", "roles": {"owner": True, "attendee": True}, "participationStatus": "accepted"},
            "p2": {"@type": "Participant", "name": "Alice Jansen", "calendarAddress": "mailto:alice@tern.test", "roles": {"attendee": True}, "participationStatus": "needs-action", "expectReply": True},
        },
    }
    bob.one("CalendarEvent/set", {"create": {"i": invite}, "sendSchedulingMessages": True}, strict=False)
    for i, (title, off, h) in enumerate([("Bob: dentist", 2, 9), ("Bob: team lunch", 3, 12), ("Bob: release", 8, 15), ("Bob: off", 12, 0)]):
        bob.one("CalendarEvent/set", {"create": {"b": {"@type": "Event", "calendarIds": {bob_cal: True}, "title": title,
                                                       "start": f"{day(off)}T{h:02d}:00:00", "timeZone": TZ, "duration": "PT1H"}}}, strict=False)
    team = bob.one("Mailbox/set", {"create": {"t": {"name": "Team announcements"}}})["created"]["t"]["id"]
    batch = {}
    for i, subject in enumerate(["New office hours", "Holiday schedule", "Welcome Daan!", "Laptop refresh", "Team photo on Friday", "Parking update"]):
        at = NOW - timedelta(days=i * 9 + 1)
        m = mail("Bob Visser <bob@tern.test>", "team@tern.test", subject, at, f"Hi team,\n\n{subject}. Details in the wiki.\n\nBob\n")
        batch[f"m{i}"] = {"blobId": bob.upload(m.as_bytes(), "message/rfc822"), "mailboxIds": {team: True},
                          "keywords": {"$seen": True} if i else {}, "receivedAt": at.strftime("%Y-%m-%dT%H:%M:%SZ")}
    bob.one("Email/import", {"emails": batch})
    read = {"mayReadItems": True, "maySetSeen": True}
    bob.one("Mailbox/set", {"update": {team: {f"shareWith/{alice.account}": read}}}, strict=False)
    bob.one("Calendar/set", {"update": {bob_cal: {f"shareWith/{alice.account}": {"mayReadItems": True, "mayReadFreeBusy": True}}}}, strict=False)

print(f"demo data: {len(messages)} messages, {len(events)} events/tasks, {len(cards)} contacts", file=sys.stderr)

# ---------------------------------------------------------------- storage limit (admin), so usage shows
def admin(calls):
    req = urllib.request.Request(f"{BASE}/jmap/", method="POST", data=json.dumps(
        {"using": ["urn:ietf:params:jmap:core", "urn:stalwart:jmap"], "methodCalls": calls}).encode())
    req.add_header("Authorization", "Basic " + base64.b64encode(b"admin:tern-admin-pw").decode())
    req.add_header("Content-Type", "application/json")
    with urllib.request.urlopen(req, timeout=10) as r:
        return json.load(r)["methodResponses"]


ids = {a["name"]: a["id"] for a in admin([["x:Account/get", {"ids": None}, "0"]])[0][1]["list"]}
admin([["x:Account/set", {"update": {ids["alice"]: {"quotas": {"maxDiskQuota": 250 * 1024 * 1024}},
                                     ids["bob"]: {"quotas": {"maxDiskQuota": 1024 * 1024 * 1024}}}}, "0"]])
