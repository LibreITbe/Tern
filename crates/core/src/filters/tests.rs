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
