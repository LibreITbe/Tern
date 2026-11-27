use super::*;

fn cond(field: Field, op: Op, value: &str) -> Condition {
    Condition {
        field,
        op,
        value: value.into(),
    }
}

fn invoices() -> Rule {
    Rule {
        name: "Invoices".into(),
        conditions: vec![cond(Field::Subject, Op::Contains, "invoice")],
        actions: vec![
            Action::Stop,
            Action::Move {
                mailbox_id: "m42".into(),
                mailbox_name: "Projects".into(),
            },
            Action::MarkRead,
        ],
        ..Default::default()
    }
}

#[test]
fn a_rule_becomes_sieve_in_a_safe_order() {
    let f = Filters {
        rules: vec![invoices()],
        ..Default::default()
    };
    let s = sieve_script(&f, &[]);
    assert!(s.starts_with("# tern-filters: {"), "{s}");
    assert!(
        s.contains(r#"require ["fileinto", "imap4flags", "mailboxid"];"#),
        "{s}"
    );
    let block = "# Invoices\nif header :contains \"subject\" \"invoice\" {\n    addflag \"\\\\Seen\";\n    fileinto :mailboxid \"m42\" \"Projects\";\n    stop;\n}";
    assert!(s.contains(block), "{s}");
}

#[test]
fn conditions_and_actions() {
    let rule = Rule {
        name: "Boss".into(),
        any: true,
        conditions: vec![
            cond(Field::From, Op::Is, "boss@work.example"),
            cond(Field::To, Op::NotContains, "list"),
            cond(Field::Body, Op::Contains, "urgent"),
            cond(Field::Subject, Op::IsNot, "x"),
            cond(Field::Subject, Op::Contains, "   "), // empty: ignored
        ],
        actions: vec![
            Action::Forward {
                address: "me@home.example".into(),
                keep: true,
            },
            Action::Flag,
            Action::Delete,
        ],
        ..Default::default()
    };
    let s = sieve_script(
        &Filters {
            rules: vec![rule],
            ..Default::default()
        },
        &[],
    );
    assert!(
        s.contains(r#"require ["body", "copy", "fileinto", "imap4flags", "special-use"];"#),
        "{s}"
    );
    assert!(s.contains(
        r#"if anyof(address :all :is "from" "boss@work.example", not header :contains ["to", "cc"] "list", body :text :contains "urgent", not header :is "subject" "x") {"#
    ), "{s}");
    let flag = s.find("addflag").unwrap();
    let fwd = s.find("redirect :copy \"me@home.example\";").unwrap();
    let trash = s
        .find("fileinto :specialuse \"\\\\Trash\" \"Trash\";")
        .unwrap();
    assert!(flag < fwd && fwd < trash);
}

#[test]
fn strings_are_escaped() {
    let rule = Rule {
        name: "Evil\n}\nkeep;".into(),
        conditions: vec![cond(Field::Subject, Op::Contains, r#"a "quote" \ back"#)],
        actions: vec![Action::Flag],
        ..Default::default()
    };
    let s = sieve_script(
        &Filters {
            rules: vec![rule],
            ..Default::default()
        },
        &[],
    );
    assert!(s.contains(r#""a \"quote\" \\ back""#), "{s}");
    // The name is a comment on one line: it can't inject commands.
    assert!(s.contains("# Evil } keep;\n"), "{s}");
    assert!(!s.contains("\nkeep;"), "{s}");
}

#[test]
fn disabled_and_incomplete_rules_are_left_out() {
    let mut off = invoices();
    off.enabled = false;
    let empty = Rule {
        name: "Nothing".into(),
        ..Default::default()
    };
    let f = Filters {
        rules: vec![off, empty],
        ..Default::default()
    };
    assert!(!f.needs_script());
    let s = sieve_script(&f, &[]);
    assert!(!s.contains("if "), "{s}");
    assert!(!s.contains("require"), "{s}");
    // But they are kept (in the JSON) for editing.
    assert_eq!(filters_from_script(&s).unwrap(), f);
}

#[test]
fn out_of_office_comes_first_and_skips_robots() {
    let f = Filters {
        rules: vec![invoices()],
        vacation: Vacation {
            enabled: true,
            from_date: Some("2026-12-20".into()),
            to_date: Some("2027-01-04".into()),
            subject: "Away".into(),
            text: "Back on the 5th.\nRegards".into(),
        },
        ..Default::default()
    };
    let s = sieve_script(&f, &["alice@example.com".into()]);
    assert!(
        s.contains(r#""date""#) && s.contains("\"relational\"") && s.contains("\"vacation\""),
        "{s}"
    );
    let vacation = s.find("vacation :days 3").unwrap();
    assert!(
        vacation < s.find("# Invoices").unwrap(),
        "replies even to filed mail"
    );
    assert!(s.contains(r#"currentdate :value "ge" "date" "2026-12-20""#));
    assert!(s.contains(r#"currentdate :value "le" "date" "2027-01-04""#));
    assert!(s.contains(r#"not exists ["list-id", "list-unsubscribe", "auto-submitted"]"#));
    assert!(
        s.contains(
            r#":subject "Away" :addresses ["alice@example.com"] "Back on the 5th.
Regards";"#
        ),
        "{s}"
    );
}

#[test]
fn extra_sieve_is_appended_with_its_requires_first() {
    let f = Filters {
        rules: vec![invoices()],
        extra: "require \"reject\";\nif size :over 10M { reject \"too big\"; }".into(),
        ..Default::default()
    };
    assert!(f.needs_script());
    let s = sieve_script(&f, &[]);
    let req = s.find("require \"reject\";").unwrap();
    assert!(req < s.find("# Invoices").unwrap());
    assert!(
        s.trim_end()
            .ends_with("if size :over 10M { reject \"too big\"; }"),
        "{s}"
    );
}

#[test]
fn round_trip_and_foreign_scripts() {
    let f = Filters {
        rules: vec![invoices()],
        extra: "# hi".into(),
        ..Default::default()
    };
    assert_eq!(filters_from_script(&sieve_script(&f, &[])).unwrap(), f);
    assert_eq!(filters_from_script("require \"fileinto\";\nkeep;"), None);
}

#[test]
fn validation() {
    let ok = Filters {
        rules: vec![invoices()],
        ..Default::default()
    };
    assert!(validate(&ok).is_ok());
    let mut no_cond = invoices();
    no_cond.conditions.clear();
    assert_eq!(
        validate(&Filters {
            rules: vec![no_cond],
            ..Default::default()
        })
        .unwrap_err(),
        "Invoices: add a condition"
    );
    let mut bad_forward = invoices();
    bad_forward.name = String::new();
    bad_forward.actions = vec![Action::Forward {
        address: "nope".into(),
        keep: true,
    }];
    assert!(
        validate(&Filters {
            rules: vec![bad_forward],
            ..Default::default()
        })
        .unwrap_err()
        .starts_with("Rule 1:")
    );
    let mut v = Filters {
        vacation: Vacation {
            enabled: true,
            ..Default::default()
        },
        ..Default::default()
    };
    assert!(validate(&v).is_err(), "needs a text");
    v.vacation.text = "away".into();
    v.vacation.from_date = Some("2026-1-5".into());
    assert!(validate(&v).is_err(), "padded dates only");
    v.vacation.from_date = Some("2026-02-01".into());
    v.vacation.to_date = Some("2026-01-01".into());
    assert!(validate(&v).is_err(), "order");
    v.vacation.to_date = Some("2026-02-03".into());
    assert!(validate(&v).is_ok());
}

fn screener_on() -> Screener {
    Screener {
        enabled: true,
        allowed: vec!["Ann@Example.com".into(), "friends.example".into()],
        blocked: vec!["spam@bad.example".into(), "@worse.example".into()],
        mailbox_id: "scr1".into(),
        mailbox_name: "Screener".into(),
    }
}

#[test]
fn screener_blocks_first_then_screens_last() {
    let f = Filters {
        rules: vec![invoices()],
        vacation: Vacation {
            enabled: true,
            text: "away".into(),
            ..Default::default()
        },
        screener: screener_on(),
        extra: "# by hand".into(),
        ..Default::default()
    };
    assert!(f.needs_script());
    let s = sieve_script_with(
        &f,
        &["me@mine.example".into()],
        &["bob@contacts.example".into()],
    );
    assert!(s.contains("\"variables\""), "{s}");
    let blocked = s.find("# Blocked senders").unwrap();
    let vacation = s.find("# Out of office").unwrap();
    let rule = s.find("# Invoices").unwrap();
    let screen = s.find("# Screener").unwrap();
    let extra = s.find("\n# by hand").unwrap();
    assert!(blocked < vacation && vacation < rule && rule < screen && screen < extra);
    assert!(s.contains(
        "if anyof(address :all :is \"from\" [\"spam@bad.example\"], address :domain :is \"from\" [\"worse.example\"]) {\n    addflag \"\\\\Seen\";\n    fileinto :specialuse \"\\\\Trash\" \"Trash\";\n    stop;\n}"
    ), "{s}");
    // A rule that files marks the mail, so the screener leaves it alone.
    assert!(
        s.contains(
            "fileinto :mailboxid \"m42\" \"Projects\";\n    set \"tern_filed\" \"1\";\n    stop;"
        ),
        "{s}"
    );
    assert!(s.contains(
        "if allof(string :is \"${tern_filed}\" \"\", not header :is \"x-spam-status\" \"Yes\", not header :contains \"x-spam-score\" \"spam,\", not anyof(address :all :is \"from\" [\"ann@example.com\", \"me@mine.example\", \"bob@contacts.example\"], address :domain :is \"from\" [\"friends.example\"])) {\n    fileinto :mailboxid \"scr1\" \"Screener\";\n    stop;\n}"
    ), "{s}");
    // Known people aren't stored: the JSON holds only the user's lists.
    assert!(!s.lines().next().unwrap().contains("bob@contacts.example"));
    assert_eq!(filters_from_script(&s).unwrap(), f);
}

#[test]
fn screener_off_keeps_blocking_and_rules_untouched() {
    let mut f = Filters {
        rules: vec![invoices()],
        screener: screener_on(),
        ..Default::default()
    };
    f.screener.enabled = false;
    let s = sieve_script_with(&f, &[], &["bob@contacts.example".into()]);
    assert!(s.contains("# Blocked senders"));
    assert!(!s.contains("# Screener") && !s.contains("tern_filed") && !s.contains("variables"));
    assert!(!s.contains("bob@contacts.example"));
    // Off with nobody blocked: no script needed for it.
    let plain = Filters {
        screener: Screener {
            allowed: vec!["ann@example.com".into()],
            ..Default::default()
        },
        ..Default::default()
    };
    assert!(!plain.needs_script());
    assert!(!sieve_script(&plain, &[]).contains("if "));
}

#[test]
fn screener_with_nobody_approved_and_flag_only_rules() {
    let flag_only = Rule {
        name: "Flag boss".into(),
        conditions: vec![cond(Field::From, Op::Contains, "boss")],
        actions: vec![Action::Flag],
        ..Default::default()
    };
    let forward_away = Rule {
        name: "Away".into(),
        conditions: vec![cond(Field::Subject, Op::Contains, "x")],
        actions: vec![Action::Forward {
            address: "a@b.example".into(),
            keep: false,
        }],
        ..Default::default()
    };
    let f = Filters {
        rules: vec![flag_only, forward_away],
        screener: Screener {
            enabled: true,
            mailbox_id: "scr1".into(),
            ..Default::default()
        },
        ..Default::default()
    };
    let s = sieve_script(&f, &[]);
    // Flagging alone doesn't file: the screener still applies (with the flag).
    assert!(
        s.contains(
            "# Flag boss\nif header :contains \"from\" \"boss\" {\n    addflag \"\\\\Flagged\";\n}"
        ),
        "{s}"
    );
    assert!(
        s.contains("redirect \"a@b.example\";\n    set \"tern_filed\" \"1\";"),
        "{s}"
    );
    // No list at all: no empty string list (invalid Sieve).
    assert!(!s.split_once('\n').unwrap().1.contains("[]"), "{s}");
    assert!(s.contains("if allof(string :is \"${tern_filed}\" \"\", not header :is \"x-spam-status\" \"Yes\", not header :contains \"x-spam-score\" \"spam,\") {"), "{s}");
    // Without a folder yet (not saved through the server), nothing is screened.
    let mut no_box = f.clone();
    no_box.screener.mailbox_id.clear();
    assert!(!sieve_script(&no_box, &[]).contains("# Screener"));
}

#[test]
fn old_scripts_without_screener_read_as_off() {
    let old = r#"# tern-filters: {"rules":[],"vacation":{"enabled":false,"fromDate":null,"toDate":null,"subject":"","text":""},"extra":""}
keep;"#;
    let f = filters_from_script(old).unwrap();
    assert_eq!(f.screener, Screener::default());
    let partial = r#"# tern-filters: {"screener":{"enabled":true,"blocked":["x@y.example"]}}"#;
    let f = filters_from_script(partial).unwrap();
    assert!(f.screener.enabled && f.screener.allowed.is_empty());
    assert_eq!(f.screener.blocked, vec!["x@y.example".to_owned()]);
}

#[test]
fn sender_entries_and_decisions() {
    assert_eq!(
        sender_entry(" Ann@Example.COM "),
        Some(SenderEntry::Address("ann@example.com".into()))
    );
    assert_eq!(
        sender_entry("@Example.com"),
        Some(SenderEntry::Domain("example.com".into()))
    );
    assert_eq!(
        sender_entry("example.com"),
        Some(SenderEntry::Domain("example.com".into()))
    );
    for bad in ["", "nodot", "a b@c.d", "\"x\"@y.z", "ex\"ample.com", ".com"] {
        assert_eq!(sender_entry(bad), None, "{bad}");
    }
    let mut s = Screener::default();
    s.decide("Ann@example.com", false);
    assert_eq!(s.blocked, vec!["ann@example.com".to_owned()]);
    s.decide("ann@EXAMPLE.com", true);
    assert!(s.blocked.is_empty());
    assert_eq!(s.allowed, vec!["ann@example.com".to_owned()]);
    let f = Filters {
        screener: Screener {
            allowed: vec!["nope".into()],
            ..Default::default()
        },
        ..Default::default()
    };
    assert_eq!(
        validate(&f).unwrap_err(),
        "Screener: not an address or domain: nope"
    );
}

#[test]
fn known_people_are_trimmed_to_fit() {
    let f = Filters {
        screener: Screener {
            enabled: true,
            mailbox_id: "scr1".into(),
            ..Default::default()
        },
        ..Default::default()
    };
    let known: Vec<String> = (0..2000)
        .map(|i| format!("person{i}@example.com"))
        .collect();
    let (full, n) = sieve_script_fitting(&f, &[], &known, 1_000_000);
    assert_eq!(n, 2000);
    let (fits, n) = sieve_script_fitting(&f, &[], &known, 20_000);
    assert!(fits.len() <= 20_000 && n < 2000 && n > 500, "{n}");
    assert!(full.len() > 20_000);
    // The most relevant (first) ones stay.
    assert!(fits.contains("person0@example.com") && !fits.contains("person1999@"));
}

#[test]
fn a_rule_from_a_message_matches_the_sender_address() {
    let rule = sender_rule(
        "Mail from Bob",
        " Bob@Example.com ",
        Action::Move {
            mailbox_id: "m7".into(),
            mailbox_name: "Bob".into(),
        },
    )
    .unwrap();
    assert_eq!(
        rule.conditions,
        vec![cond(Field::From, Op::Is, "bob@example.com")]
    );
    let mut f = Filters::default();
    assert!(f.add_rule_once(rule.clone()));
    assert!(!f.add_rule_once(rule.clone()), "not twice");
    assert_eq!(f.rules.len(), 1);
    let s = sieve_script(&f, &[]);
    assert!(
        s.contains("# Mail from Bob\nif address :all :is \"from\" \"bob@example.com\" {\n    fileinto :mailboxid \"m7\" \"Bob\";\n}"),
        "{s}"
    );

    let read = sender_rule("r", "bob@example.com", Action::MarkRead).unwrap();
    let delete = sender_rule("d", "bob@example.com", Action::Delete).unwrap();
    assert!(f.add_rule_once(read) && f.add_rule_once(delete));
    let s = sieve_script(&f, &[]);
    assert!(
        s.contains(
            "if address :all :is \"from\" \"bob@example.com\" {\n    addflag \"\\\\Seen\";\n}"
        ),
        "{s}"
    );
    assert!(
        s.contains("fileinto :specialuse \"\\\\Trash\" \"Trash\";"),
        "{s}"
    );
    validate(&f).unwrap();

    // Only one plain address, and only these actions.
    assert_eq!(
        sender_rule("x", "a@b.example, c@d.example", Action::MarkRead),
        None
    );
    assert_eq!(sender_rule("x", "@b.example", Action::MarkRead), None);
    assert_eq!(sender_rule("x", "bob@example.com", Action::Stop), None);
}
