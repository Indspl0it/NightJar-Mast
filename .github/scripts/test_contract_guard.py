import unittest

import contract_guard as g

FROZEN = g.parse_patterns(
    """
# comment
settings.gradle.kts
gradle/libs.versions.toml
contract/src/main/proto/**
core/api/src/main/**
"""
)


def run(files, labels=(), base="main", head="dev-x", others=()):
    return g.check(list(files), list(labels), base, head, FROZEN, list(others))


class FrozenPathsTest(unittest.TestCase):
    def test_frozen_edit_without_label_fails_and_lists_paths(self):
        errors = run(["settings.gradle.kts", "app/src/Foo.kt", "contract/src/main/proto/a/b.proto"])
        self.assertEqual(1, len(errors))
        self.assertIn("settings.gradle.kts", errors[0])
        self.assertIn("contract/src/main/proto/a/b.proto", errors[0])
        self.assertNotIn("Foo.kt", errors[0])

    def test_frozen_edit_with_label_passes(self):
        self.assertEqual([], run(["core/api/src/main/kotlin/A.kt"], ["contract-change"]))

    def test_unfrozen_edit_passes(self):
        self.assertEqual([], run(["app/src/main/kotlin/A.kt"]))

    def test_glob_star_stays_in_one_folder(self):
        self.assertFalse(g.matches("a/b/c.kt", ["a/*.kt"]))
        self.assertTrue(g.matches("a/c.kt", ["a/*.kt"]))

    def test_double_star_crosses_folders(self):
        self.assertTrue(g.matches("core/api/src/main/x/y/Z.kt", ["core/api/src/main/**"]))
        self.assertFalse(g.matches("core/api/src/test/Z.kt", ["core/api/src/main/**"]))

    def test_comments_and_blank_lines_ignored(self):
        self.assertEqual(["a", "b"], g.parse_patterns("# x\n\n a \nb\n"))


class OneContractChangeTest(unittest.TestCase):
    def test_second_labelled_pr_fails(self):
        errors = run(["settings.gradle.kts"], ["contract-change"], others=[7])
        self.assertEqual(1, len(errors))
        self.assertIn("one contract change at a time", errors[0])
        self.assertIn("#7", errors[0])

    def test_single_labelled_pr_passes(self):
        self.assertEqual([], run(["settings.gradle.kts"], ["contract-change"]))

    def test_other_prs_ignored_without_label(self):
        self.assertEqual([], run(["app/A.kt"], [], others=[7]))


class SchemaPathsTest(unittest.TestCase):
    PATHS = [
        "core/store/schemas/1.json",
        "core/store/src/main/schema/a.sql",
        "core/store/src/main/migrations/m1.sql",
    ]

    def test_each_schema_path_without_label_fails(self):
        for p in self.PATHS:
            with self.subTest(path=p):
                errors = run([p])
                self.assertEqual(1, len(errors))
                self.assertIn(p, errors[0])

    def test_schema_path_with_label_passes(self):
        for p in self.PATHS:
            with self.subTest(path=p):
                self.assertEqual([], run([p], ["schema-change"]))

    def test_contract_label_does_not_replace_schema_label(self):
        self.assertEqual(1, len(run([self.PATHS[0]], ["contract-change"])))

    def test_other_store_paths_pass(self):
        self.assertEqual([], run(["core/store/src/main/kotlin/A.kt"]))


class HeadBranchTest(unittest.TestCase):
    def test_non_dev_head_into_main_fails(self):
        self.assertEqual(["PRs into main come only from dev-* branches"], run([], head="feature/x"))

    def test_dev_head_into_main_passes(self):
        self.assertEqual([], run([], head="dev-guard-script"))

    def test_non_dev_head_into_other_base_passes(self):
        self.assertEqual([], run([], base="dev-integration", head="feature/x"))


# Fixture IDs are built from parts at run time, so this
# file never holds one as a literal.
def _id(prefix, number):
    return prefix + "-" + number


TASK_ID = _id("T" + "K", "00.01.2")
STORY_ID = _id("S" + "T", "07.01")
RULE_ID = _id("R", "30")


def commit(message, sha="abcdef1234"):
    return {"sha": sha, "message": message}


def entry(name, patch="", status="added", changes=1):
    return {"filename": name, "status": status, "patch": patch, "changes": changes}


def scan(commits=(), entries=(), head="dev-x"):
    return g.scan(list(commits), list(entries), head)


class CommitMessageTest(unittest.TestCase):
    def test_requirement_id_in_message_fails(self):
        for ident in (TASK_ID, STORY_ID, RULE_ID):
            with self.subTest(ident=ident):
                errors, _ = scan([commit("Add thing\n\nSee " + ident + " for why.")])
                self.assertEqual(1, len(errors))
                self.assertIn("abcdef12 line 3", errors[0])

    def test_one_digit_rule_number_and_plain_words_pass(self):
        message = "Fix the R-1 range and the US-ASCII table.\n\nWord " + "T" + "K" + " alone."
        errors, _ = scan([commit(message)])
        self.assertEqual([], errors)

    def test_id_inside_longer_word_passes(self):
        errors, _ = scan([commit("Handle FOO" + _id("T" + "K", "1"))])
        self.assertEqual([], errors)

    def test_clean_message_passes(self):
        self.assertEqual(([], []), scan([commit("Add guard\n\nBody in words.")]))

    def test_every_commit_is_scanned(self):
        errors, _ = scan([commit("ok"), commit("bad " + TASK_ID, sha="1234567890")])
        self.assertIn("12345678", errors[0])


class BranchNameTest(unittest.TestCase):
    def test_id_in_head_branch_fails(self):
        errors, _ = scan(head="dev-" + TASK_ID)
        self.assertEqual(1, len(errors))
        self.assertIn("head branch", errors[0])

    def test_word_branch_passes(self):
        self.assertEqual(([], []), scan(head="dev-guard-script"))


class AddedLinesTest(unittest.TestCase):
    def test_added_line_with_id_fails_with_line_number(self):
        patch = "@@ -1,2 +10,3 @@\n context\n-old " + TASK_ID + "\n+new line\n+// " + TASK_ID + " here\n"
        errors, _ = scan(entries=[entry("a/B.kt", patch, "modified")])
        self.assertEqual(1, len(errors))
        self.assertIn("a/B.kt:12:", errors[0])

    def test_removed_and_context_lines_are_ignored(self):
        patch = "@@ -1,2 +1,2 @@\n " + TASK_ID + "\n-" + TASK_ID + "\n+clean\n"
        self.assertEqual(([], []), scan(entries=[entry("a/B.kt", patch, "modified")]))

    def test_removed_file_is_not_scanned(self):
        patch = "@@ -1 +0,0 @@\n+" + TASK_ID
        self.assertEqual(([], []), scan(entries=[entry("a/B.kt", patch, "removed")]))

    def test_missing_patch_gives_a_note_not_a_failure(self):
        errors, notes = scan(entries=[{"filename": "big.bin", "status": "added", "changes": 5}])
        self.assertEqual([], errors)
        self.assertEqual(1, len(notes))
        self.assertIn("big.bin", notes[0])

    def test_added_lines_tracks_numbers(self):
        patch = "@@ -5,3 +5,4 @@\n a\n+b\n c\n+d\n"
        self.assertEqual([(6, "b"), (8, "d")], list(g.added_lines(patch)))


class PathTest(unittest.TestCase):
    def test_id_in_new_path_fails(self):
        errors, _ = scan(entries=[entry("docs/" + TASK_ID + ".txt")])
        self.assertEqual(1, len(errors))
        self.assertIn("paths", errors[0])

    def test_id_in_renamed_path_fails(self):
        errors, _ = scan(entries=[entry("x/" + STORY_ID + "/a.kt", status="renamed", changes=0)])
        self.assertEqual(1, len(errors))

    def test_id_in_removed_path_passes(self):
        self.assertEqual(([], []), scan(entries=[entry("x/" + STORY_ID + "/a.kt", status="removed")]))


class MarkdownTest(unittest.TestCase):
    def test_internal_markdown_fails(self):
        for name in ("PRD.md", "notes/plan.md", "app/NOTES.md", "plans/x.MD", "a/b.markdown", "readme.md"):
            with self.subTest(name=name):
                errors, _ = scan(entries=[entry(name)])
                self.assertEqual(1, len(errors))
                self.assertIn(name, errors[0])

    def test_public_markdown_passes(self):
        names = (
            "README.md",
            "CHANGELOG.md",
            "CONTRIBUTING.md",
            "SECURITY.md",
            "docs/guide/a.md",
            "website/src/content/docs/intro.md",
            ".github/PULL_REQUEST_TEMPLATE.md",
            ".github/ISSUE_TEMPLATE/bug.md",
        )
        for name in names:
            with self.subTest(name=name):
                self.assertEqual(([], []), scan(entries=[entry(name)]))

    def test_removed_internal_markdown_passes(self):
        self.assertEqual(([], []), scan(entries=[entry("PRD.md", status="removed")]))

    def test_other_extensions_pass(self):
        self.assertEqual(([], []), scan(entries=[entry("a/notes.txt")]))


class PullRequestTextTest(unittest.TestCase):
    def test_id_in_title_fails(self):
        errors, _ = g.scan([], [], "dev-x", pr_title="Do " + TASK_ID)
        self.assertEqual(1, len(errors))
        self.assertIn("title", errors[0])

    def test_id_in_body_fails(self):
        body = "Summary\n\nSee " + RULE_ID
        errors, _ = g.scan([], [], "dev-x", pr_body=body)
        self.assertEqual(1, len(errors))
        self.assertIn("description line 3", errors[0])

    def test_empty_or_missing_body_passes(self):
        self.assertEqual(([], []), g.scan([], [], "dev-x", pr_title="Add guard", pr_body=None))


class LimitsTest(unittest.TestCase):
    def test_too_many_commits_fails_closed(self):
        errors = g.check_limits(251, 250, 3, 3)
        self.assertEqual(1, len(errors))
        self.assertIn("251 commits", errors[0])

    def test_too_many_files_fails_closed(self):
        errors = g.check_limits(1, 1, 3001, 3000)
        self.assertEqual(1, len(errors))
        self.assertIn("3001 files", errors[0])

    def test_partial_read_fails(self):
        self.assertEqual(2, len(g.check_limits(5, 4, 5, 3)))

    def test_full_read_passes(self):
        self.assertEqual([], g.check_limits(250, 250, 3000, 3000))


class NoPatchFileTest(unittest.TestCase):
    @staticmethod
    def fetcher(head=None, base=None):
        files = {"head": head, "base": base}
        return lambda side, path: files[side]

    def big(self, status="added", **kw):
        e = {"filename": "big.txt", "status": status, "changes": 9000}
        e.update(kw)
        return e

    def test_added_text_file_is_scanned_from_blob(self):
        head = ("ok\n" + "// " + TASK_ID + "\n").encode()
        errors, notes = g.scan([], [self.big()], "dev-x", fetch=self.fetcher(head=head))
        self.assertEqual(1, len(errors))
        self.assertIn("big.txt:2:", errors[0])
        self.assertEqual([], notes)

    def test_modified_file_ignores_lines_the_base_already_has(self):
        old = "// " + TASK_ID + "\nkeep\n"
        new = old + "fresh\n"
        errors, _ = g.scan([], [self.big("modified")], "dev-x", fetch=self.fetcher(new.encode(), old.encode()))
        self.assertEqual([], errors)

    def test_modified_file_flags_new_line(self):
        old = "keep\n"
        new = old + "// " + STORY_ID + "\n"
        errors, _ = g.scan([], [self.big("modified")], "dev-x", fetch=self.fetcher(new.encode(), old.encode()))
        self.assertEqual(1, len(errors))
        self.assertIn("big.txt:2:", errors[0])

    def test_renamed_file_compares_with_old_name(self):
        seen = []

        def fetch(side, path):
            seen.append((side, path))
            return b"same\n"

        entry_ = self.big("renamed", previous_filename="old.txt")
        errors, _ = g.scan([], [entry_], "dev-x", fetch=fetch)
        self.assertEqual([], errors)
        self.assertIn(("base", "old.txt"), seen)

    def test_binary_file_gives_a_note(self):
        errors, notes = g.scan([], [self.big()], "dev-x", fetch=self.fetcher(head=b"\x00\x01\x02"))
        self.assertEqual([], errors)
        self.assertEqual(1, len(notes))

    def test_new_lines_counts_duplicates(self):
        self.assertEqual([(3, "a")], list(g.new_lines("a\na\na", "a\na")))


if __name__ == "__main__":
    unittest.main()
