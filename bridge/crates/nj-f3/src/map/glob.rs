//! Whole-text match with `*` wildcards.

/// The most comparison steps one match may take. A pattern of at most 512 bytes against a
/// template of at most 4096 bytes needs fewer in practice; the cap only stops crafted input.
pub const MAX_GLOB_STEPS: u32 = 4_000_000;

/// The result of one match.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum GlobMatch {
    /// The whole text matches the whole pattern.
    Yes,
    /// The text does not match.
    No,
    /// The match took more than [`MAX_GLOB_STEPS`] steps and was stopped. Treat it as no match.
    Budget,
}

/// Matches the whole `text` against the whole `pattern`. A `*` matches any bytes, also none.
/// No other byte is special. Comparing bytes gives the same result as comparing characters,
/// because UTF-8 sequences of different characters never match byte for byte.
///
/// This is the classic single-backtrack wildcard match: on a mismatch it moves the newest star
/// one byte further. It takes at most `pattern.len() * text.len()` steps.
pub fn glob(pattern: &[u8], text: &[u8]) -> GlobMatch {
    let mut budget = MAX_GLOB_STEPS;
    glob_within(pattern, text, &mut budget)
}

/// The same as [`glob`], but the match takes its steps from `budget` and leaves what it did not
/// use there. It stops with [`GlobMatch::Budget`] when the budget runs out. A caller that shares
/// one budget over many matches so caps the total work.
pub fn glob_within(pattern: &[u8], text: &[u8], budget: &mut u32) -> GlobMatch {
    let mut p: usize = 0;
    let mut t: usize = 0;
    // The position after the newest star in the pattern, and the text position it matched to.
    let mut star: Option<(usize, usize)> = None;
    while let Some(&byte) = text.get(t) {
        let Some(left) = budget.checked_sub(1) else {
            return GlobMatch::Budget;
        };
        *budget = left;
        match pattern.get(p) {
            Some(b'*') => {
                p = p.saturating_add(1);
                star = Some((p, t));
            }
            Some(&want) if want == byte => {
                p = p.saturating_add(1);
                t = t.saturating_add(1);
            }
            _ => match star {
                Some((after_star, matched)) => {
                    let next = matched.saturating_add(1);
                    star = Some((after_star, next));
                    p = after_star;
                    t = next;
                }
                None => return GlobMatch::No,
            },
        }
    }
    while pattern.get(p) == Some(&b'*') {
        p = p.saturating_add(1);
    }
    if p == pattern.len() {
        GlobMatch::Yes
    } else {
        GlobMatch::No
    }
}

#[cfg(test)]
mod tests {
    use super::{GlobMatch, glob};

    fn yes(pattern: &str, text: &str) -> bool {
        glob(pattern.as_bytes(), text.as_bytes()) == GlobMatch::Yes
    }

    #[test]
    fn literal_patterns_match_the_whole_text_only() {
        assert!(yes("abc", "abc"));
        assert!(!yes("abc", "abcd"));
        assert!(!yes("abcd", "abc"));
        assert!(yes("", ""));
        assert!(!yes("", "a"));
    }

    #[test]
    fn a_star_matches_any_run_also_an_empty_one() {
        assert!(yes("*", ""));
        assert!(yes("*", "anything"));
        assert!(yes("a*c", "ac"));
        assert!(yes("a*c", "abbbc"));
        assert!(yes("redir_* %d", "redir_net_type %d"));
        assert!(yes(
            "RRC PAGING: UE ID (*IMSI*",
            "RRC PAGING: UE ID (IMSI), x = %d"
        ));
        assert!(!yes("a*c", "abcd"));
        assert!(yes("a*c*", "abcd"));
        assert!(yes("**", "x"));
    }

    #[test]
    fn backtracking_finds_a_later_match() {
        assert!(yes("*ab", "aab"));
        assert!(yes("a*b*c", "a b x b c"));
        assert!(!yes("a*b*c", "a b x b d"));
    }

    #[test]
    fn multibyte_text_matches_byte_for_byte() {
        assert!(yes("é*ü", "é and ü"));
        assert!(!yes("é", "e"));
    }
}
