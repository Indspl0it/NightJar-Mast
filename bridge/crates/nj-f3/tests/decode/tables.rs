//! Database lookups as the decoder uses them: string table, sections, selectors, line ends.

use std::sync::Arc;

use nj_f3::decode::{F3Decoder, StringSource};
use nj_f3::qdb::{QdbSet, Section};

use crate::support::{
    MAIN_GUID, MAIN_SELECTOR, MAIN_TEXT, MT_STRING_HASH, Must, NBR_HASH, OEM_GUID, OEM_SELECTOR,
    OEM_TEXT, STORE_HASH, SYN_STRING, SYN_STRING_COLONS, TestResult, compact, diag_time,
    golden_set, index_from_text,
};

#[test]
fn string_table_resolves_string_arguments() -> TestResult {
    let set = golden_set()?;
    let main = set
        .get(&nj_f3::qdb::QdbGuid::parse(MAIN_GUID).must()?)
        .must()?;
    assert_eq!(main.string(SYN_STRING).as_deref(), Some("synthetic string"));
    assert_eq!(
        main.string(SYN_STRING_COLONS).as_deref(),
        Some("with: colons: inside: it: here: ok")
    );
    assert_eq!(main.string(1).as_deref(), None);
    let oem = set.by_selector(OEM_SELECTOR).must()?;
    assert_eq!(
        oem.string(SYN_STRING).as_deref(),
        None,
        "the OEM database has no string table"
    );
    Ok(())
}

#[test]
fn golden_set_routes_and_keeps_sections_apart() -> TestResult {
    let set = golden_set()?;
    let main = set.by_selector(MAIN_SELECTOR).must()?;
    assert!(main.lookup(Section::Content, NBR_HASH).is_some());
    assert!(main.lookup(Section::Mtrace, NBR_HASH).is_none());
    assert!(main.lookup(Section::Mtrace, MT_STRING_HASH).is_some());
    assert!(main.lookup(Section::Content, MT_STRING_HASH).is_none());
    // A string row with five colons is a string, not a Content or Mtrace row.
    assert!(main.lookup(Section::Content, SYN_STRING_COLONS).is_none());
    assert!(main.lookup(Section::Mtrace, SYN_STRING_COLONS).is_none());
    assert!(set.by_selector([0, 0]).is_none());
    Ok(())
}

#[test]
fn carriage_returns_do_not_change_the_decoded_text() -> TestResult {
    let lf = String::from_utf8(MAIN_TEXT.to_vec()).must()?;
    let crlf = lf.replace('\n', "\r\n");
    let set = QdbSet::new(vec![index_from_text(MAIN_GUID, crlf.as_bytes())?]).must()?;
    let main = set.by_selector(MAIN_SELECTOR).must()?;
    assert_eq!(main.string(SYN_STRING).as_deref(), Some("synthetic string"));
    let mut decoder = F3Decoder::new(Arc::new(set)).must()?;
    let frame = compact(diag_time(1, 0), STORE_HASH, MAIN_SELECTOR, 1, &[3]);
    let record = decoder.decode_frame(&frame, 1).must()?.must()?;
    assert_eq!(
        record.text.as_deref(),
        Some("store_set: cannot reserve the version table: type 3.")
    );
    Ok(())
}

#[test]
fn oem_database_alone_decodes_only_its_own_selector() -> TestResult {
    let set = QdbSet::new(vec![index_from_text(OEM_GUID, OEM_TEXT)?]).must()?;
    let mut decoder = F3Decoder::new(Arc::new(set)).must()?;
    let oem = decoder
        .decode_frame(
            &compact(diag_time(1, 0), STORE_HASH, OEM_SELECTOR, 1, &[3]),
            1,
        )
        .must()?
        .must()?;
    assert_eq!(oem.text.as_deref(), Some("oem worker counter is 3"));
    let main = decoder
        .decode_frame(
            &compact(diag_time(1, 0), STORE_HASH, MAIN_SELECTOR, 1, &[3]),
            2,
        )
        .must()?
        .must()?;
    assert_eq!(main.text, None);
    assert_eq!(decoder.stats().unknown_selector, 1);
    Ok(())
}

#[test]
fn empty_set_is_refused() -> TestResult {
    let error = F3Decoder::new(Arc::new(QdbSet::default())).err().must()?;
    assert!(error.is_input_error());
    Ok(())
}
