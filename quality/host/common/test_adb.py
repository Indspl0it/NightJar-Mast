"""Tests for the banned-command guard in adb.py. Standard library only.

Every banned form must be refused before adb starts, so these tests need no device and no adb.
"""

import unittest
from unittest import mock

import adb


class BannedCommandsThroughRun(unittest.TestCase):
    def assert_refused(self, args):
        with mock.patch.object(adb.subprocess, "run") as sub:
            with self.assertRaises(adb.AdbError):
                adb.run(args)
            sub.assert_not_called()

    def test_reboot_edl_is_refused(self):
        self.assert_refused(["reboot", "edl"])

    def test_reboot_bootloader_is_refused(self):
        self.assert_refused(["reboot", "bootloader"])

    def test_shell_reboot_bootloader_is_refused(self):
        self.assert_refused(["shell", "reboot bootloader"])

    def test_fastboot_is_refused(self):
        self.assert_refused(["fastboot", "flash", "boot", "boot.img"])

    def test_dd_is_refused(self):
        self.assert_refused(["shell", "dd if=/dev/zero of=/dev/block/sda1"])

    def test_rm_under_data_vendor_is_refused(self):
        self.assert_refused(["shell", "rm -rf /data/vendor/x"])

    def test_rm_under_mnt_vendor_is_refused(self):
        self.assert_refused(["shell", "rm /mnt/vendor/persist/x"])


class BannedCommandsThroughShell(unittest.TestCase):
    def test_shell_refuses_fastboot(self):
        with self.assertRaises(adb.AdbError):
            adb.shell("fastboot reboot")

    def test_root_shell_refuses_dd(self):
        with self.assertRaises(adb.AdbError):
            adb.root_shell("dd if=/dev/zero of=/dev/block/sda1")


class AllowedCommands(unittest.TestCase):
    def test_plain_commands_pass_the_guard(self):
        for command in ("ls /data/local", "rm /sdcard/a", "cat add.txt", "reboot"):
            adb._refuse_banned(command)


if __name__ == "__main__":
    unittest.main()
