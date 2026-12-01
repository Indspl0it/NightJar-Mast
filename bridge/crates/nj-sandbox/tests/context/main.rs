//! SELinux context report and root provider table.

use nj_sandbox::context::{
    ContextError, ContextReport, DomainClass, ProviderTable, SelinuxContext, classify,
    parse_enforce,
};

#[cfg(test)]
fn ctx(text: &str) -> SelinuxContext {
    SelinuxContext::parse(text.as_bytes()).expect("a valid test context")
}

#[test]
fn the_builtin_table_has_the_three_providers_and_no_problem() {
    let table = ProviderTable::builtin();
    assert!(table.problems().is_empty(), "{:?}", table.problems());
    let names: Vec<&str> = table.rows().iter().map(|r| r.name).collect();
    assert_eq!(names, vec!["magisk", "kernelsu", "apatch"]);
    assert_eq!(table.providers_of("magisk"), vec!["magisk", "apatch"]);
    assert_eq!(table.providers_of("ksu"), vec!["kernelsu"]);
    // Older KernelSU releases used the su domain.
    assert_eq!(table.providers_of("su"), vec!["kernelsu"]);
    assert!(table.providers_of("untrusted_app").is_empty());
}

#[test]
fn a_context_parses_with_a_level_that_has_categories_and_a_trailing_nul() {
    let parsed = ctx("u:r:magisk:s0\0");
    assert_eq!(parsed.domain, "magisk");
    assert_eq!(parsed.level, "s0");
    let app = ctx("u:r:untrusted_app:s0:c512,c768\n");
    assert_eq!(app.domain, "untrusted_app");
    assert_eq!(app.level, "s0:c512,c768");
    assert_eq!(app.to_string(), "u:r:untrusted_app:s0:c512,c768");
}

#[test]
fn bad_contexts_are_refused() {
    assert_eq!(SelinuxContext::parse(b""), Err(ContextError::Empty));
    assert_eq!(SelinuxContext::parse(b"\0\n"), Err(ContextError::Empty));
    assert_eq!(
        SelinuxContext::parse(b"u:r:magisk"),
        Err(ContextError::BadShape)
    );
    assert_eq!(
        SelinuxContext::parse(b"u:r::s0"),
        Err(ContextError::BadShape)
    );
    assert_eq!(
        SelinuxContext::parse(b"u:r:Magisk:s0"),
        Err(ContextError::BadShape)
    );
    assert_eq!(
        SelinuxContext::parse(b"u:r:ma gisk:s0"),
        Err(ContextError::BadCharacter)
    );
    assert_eq!(
        SelinuxContext::parse(&[0xff, b':', b'r']),
        Err(ContextError::BadCharacter)
    );
    let long = format!("u:r:{}:s0", "a".repeat(300));
    assert_eq!(
        SelinuxContext::parse(long.as_bytes()),
        Err(ContextError::TooLong)
    );
}

#[test]
fn the_domain_class_follows_the_table() {
    let table = ProviderTable::builtin();
    assert_eq!(
        classify(Some(&ctx("u:r:ksu:s0")), &table),
        DomainClass::Stock {
            providers: vec!["kernelsu"]
        }
    );
    assert_eq!(
        classify(Some(&ctx("u:r:app1:s0")), &table),
        DomainClass::Custom
    );
    assert_eq!(classify(None, &table), DomainClass::Unknown);
}

#[test]
fn the_enforce_file_is_read_strictly() {
    assert_eq!(parse_enforce(b"1"), Some(true));
    assert_eq!(parse_enforce(b"0\n"), Some(false));
    assert_eq!(parse_enforce(b"2"), None);
    assert_eq!(parse_enforce(b""), None);
}

#[test]
fn the_report_lists_what_it_could_not_read_and_never_guesses() {
    let table = ProviderTable::builtin();
    let ok = ContextReport::from_raw(Ok(b"u:r:magisk:s0\0".to_vec()), Ok(b"1".to_vec()), &table);
    assert!(ok.problems.is_empty());
    assert_eq!(
        ok.describe(),
        "context u:r:magisk:s0 (stock domain of magisk, apatch), SELinux enforcing"
    );

    let custom = ContextReport::from_raw(Ok(b"u:r:app1:s0".to_vec()), Ok(b"0".to_vec()), &table);
    assert_eq!(custom.class, DomainClass::Custom);
    assert_eq!(
        custom.describe(),
        "context u:r:app1:s0 (custom domain, rules can be missing), SELinux permissive"
    );

    let missing = ContextReport::from_raw(Err("cannot open".to_owned()), Ok(b"x".to_vec()), &table);
    assert_eq!(missing.class, DomainClass::Unknown);
    assert_eq!(missing.enforcing, None);
    assert_eq!(missing.problems.len(), 2);
    assert_eq!(
        missing.describe(),
        "context unknown (domain unknown), SELinux unknown"
    );
}

#[test]
fn bad_table_lines_are_skipped_and_reported() {
    let table = ProviderTable::parse(
        "# comment\n\
         good|one,two,one\n\
         Bad|x\n\
         noDomain|\n\
         three|a|b\n\
         good|z\n\
         nine|a,b,c,d,e,f,g,h,i\n",
    );
    assert_eq!(table.rows().len(), 1);
    assert_eq!(
        table.rows().first().map(|r| r.domains.clone()),
        Some(vec!["one", "two"])
    );
    assert_eq!(table.problems().len(), 5);
}
