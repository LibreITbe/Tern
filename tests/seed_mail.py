#!/usr/bin/env python3
"""Import sample mail into alice@tern.test on the test Stalwart (stdlib only).

Creates a "Projects" folder under Inbox and imports:
  - "Plain hello"         text/plain with a URL
  - "Rich newsletter"     HTML with a script, a remote tracking pixel, a cid: inline
                          image and a PDF attachment
  - "Lunch?" + "Re: Lunch?" a two-message thread
  - "Project kickoff"     in Inbox/Projects

Uses JMAP as alice: upload each RFC 5322 message, then Email/import.
"""

import base64
import json
import os
import sys
import urllib.request
from email.message import EmailMessage
from email.utils import format_datetime, make_msgid
from datetime import datetime, timedelta, timezone

BASE = os.environ.get("TERN_STALWART_URL", "http://127.0.0.1:18080")
USER, PASSWORD = "alice@tern.test", "alice-test-pw"
AUTH = "Basic " + base64.b64encode(f"{USER}:{PASSWORD}".encode()).decode()

# 1x1 transparent PNG.
PNG = base64.b64decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg=="
)


def _pdf():
    """A small but valid one-page PDF (the reader's PDF viewer can show it)."""
    text = b"BT /F1 24 Tf 72 760 Td (Quarterly report) Tj ET BT /F1 12 Tf 72 730 Td (A Tern test attachment.) Tj ET"
    objs = [
        b"<< /Type /Catalog /Pages 2 0 R >>",
        b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>",
        b"<< /Length %d >>\nstream\n%s\nendstream" % (len(text), text),
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
    ]
    out = b"%PDF-1.4\n"
    offsets = []
    for i, o in enumerate(objs, 1):
        offsets.append(len(out))
        out += b"%d 0 obj\n%s\nendobj\n" % (i, o)
    xref = len(out)
    out += b"xref\n0 %d\n0000000000 65535 f \n" % (len(objs) + 1)
    out += b"".join(b"%010d 00000 n \n" % o for o in offsets)
    out += b"trailer\n<< /Size %d /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n" % (len(objs) + 1, xref)
    return out


PDF = _pdf()


def http(method, url, body=None, content_type="application/json"):
    req = urllib.request.Request(url, data=body, method=method)
    req.add_header("Authorization", AUTH)
    if body is not None:
        req.add_header("Content-Type", content_type)
    with urllib.request.urlopen(req, timeout=10) as resp:
        return json.load(resp)


def jmap(calls):
    res = http(
        "POST",
        f"{BASE}/jmap/",
        json.dumps(
            {"using": ["urn:ietf:params:jmap:core", "urn:ietf:params:jmap:mail"], "methodCalls": calls}
        ).encode(),
    )
    for name, args, _ in res["methodResponses"]:
        if name == "error" or args.get("notCreated"):
            sys.exit(f"JMAP call failed: {json.dumps(res)}")
    return res["methodResponses"]


session = http("GET", f"{BASE}/jmap/session")
account = session["primaryAccounts"]["urn:ietf:params:jmap:mail"]
upload_url = session["uploadUrl"].replace("{accountId}", account)

mailboxes = jmap([["Mailbox/get", {"accountId": account, "properties": ["role"]}, "0"]])[0][1]["list"]
inbox = next(m["id"] for m in mailboxes if m["role"] == "inbox")
created = jmap(
    [["Mailbox/set", {"accountId": account, "create": {"p": {"name": "Projects", "parentId": inbox}}}, "0"]]
)
projects = created[0][1]["created"]["p"]["id"]

now = datetime(2026, 11, 20, 9, 0, tzinfo=timezone.utc)


def message(subject, sender, minutes, **headers):
    msg = EmailMessage()
    msg["From"] = sender
    msg["To"] = "Alice <alice@tern.test>"
    msg["Subject"] = subject
    msg["Date"] = format_datetime(now + timedelta(minutes=minutes))
    msg["Message-ID"] = headers.pop("message_id", make_msgid(domain="tern.test"))
    for k, v in headers.items():
        msg[k.replace("_", "-")] = v
    return msg


messages = []

plain = message("Plain hello", "Bob <bob@tern.test>", 0)
plain.set_content("Hi Alice,\n\nthe docs are at https://example.com/docs.\n\nBob\n")
messages.append((plain, [inbox], ["$seen"]))

rich = message("Rich newsletter", "News <news@example.com>", 10)
rich.set_content("Plain fallback")
logo_cid = make_msgid(domain="tern.test")
rich.add_alternative(
    "<html><body>"
    "<script>alert('pwned')</script>"
    '<p onclick="steal()">Hello <b>Alice</b></p>'
    '<img src="https://tracker.example/pixel.gif" width="1" height="1">'
    f'<img src="cid:{logo_cid[1:-1]}" alt="logo">'
    '<a href="javascript:alert(1)">bad link</a> '
    '<a href="https://example.com/read">read more</a>'
    "</body></html>",
    subtype="html",
)
rich.get_payload()[1].add_related(PNG, maintype="image", subtype="png", cid=logo_cid)
rich.add_attachment(PDF, maintype="application", subtype="pdf", filename="report.pdf")
messages.append((rich, [inbox], []))

lunch_id = make_msgid(domain="tern.test")
lunch = message("Lunch?", "Carol <carol@tern.test>", 20, message_id=lunch_id)
lunch.set_content("Lunch at noon?\n")
messages.append((lunch, [inbox], ["$seen"]))

reply = message("Re: Lunch?", "Alice <alice@tern.test>", 30, In_Reply_To=lunch_id, References=lunch_id)
reply.set_content("Sure!\n\n> Lunch at noon?\n")
messages.append((reply, [inbox], ["$seen", "$flagged"]))

kickoff = message("Project kickoff", "Dave <dave@tern.test>", 40)
kickoff.set_content("Kickoff is Monday.\n")
messages.append((kickoff, [projects], []))

imports = {}
for i, (msg, boxes, keywords) in enumerate(messages):
    blob = http("POST", upload_url, msg.as_bytes(), "message/rfc822")["blobId"]
    imports[f"m{i}"] = {
        "blobId": blob,
        "mailboxIds": {b: True for b in boxes},
        "keywords": {k: True for k in keywords},
        # Same spacing as the Date headers above: 10 minutes apart.
        "receivedAt": (now + timedelta(minutes=10 * i)).strftime("%Y-%m-%dT%H:%M:%SZ"),
    }

jmap([["Email/import", {"accountId": account, "emails": imports}, "0"]])
print(f"seeded {len(imports)} messages", file=sys.stderr)
