<!--
  Restore guide template. The app fills it from the backup manifest. Markers:
    {{name}}                      a value. RestoreGuideTemplate lists the names.
    <!- - if:KEY - -> ... <!- - end:KEY - ->     a part that shows only when KEY is true
    <!- - each:partition - -> ... <!- - end:partition - ->   a part for each partition
  (The markers have no space between the dashes. This header uses spaces so that it stays one comment.)
  Keys: no_backup, has_backup. Plain English (ASD-STE100).
-->
# Restore the modem partitions

<!-- if:no_backup -->
## No backup

**NightJar has no valid backup of your modem partitions.** {{no_backup_reason}}

Without a backup, this guide cannot restore your modem. Make a backup now, while the modem works.

{{backup_link}}

The steps below show the procedure. They have no file names or hashes until a backup exists.
<!-- end:no_backup -->

Use this guide when the modem does not work after a change and NightJar cannot undo it. For example, the phone has no signal, or it starts again and again. The guide works without a network connection.

**Warning:** While the modem does not work, your phone cannot make emergency calls. Keep a second phone near you until the restore is complete.

<!-- if:has_backup -->
## Your backup

- Modem build: `{{modem_build}}`
- Backup date (UTC): {{backup_date}}
- Partitions: {{partition_count}}

| Partition | File | Size (bytes) | SHA-256 |
|---|---|---|---|
<!-- each:partition -->
| `{{partition}}` | `{{file}}` | {{size}} | `{{sha256}}` |
<!-- end:partition -->

Use this backup only on this phone and with this modem build. A backup from a different phone or a different build can stop the modem.
<!-- end:has_backup -->

## What you need

- A computer with the Android platform tools (`adb` and `fastboot`).
- A USB data cable.
- A copy of the backup files on the computer. NightJar keeps the files in its private storage. Copy them to the computer before you need them.
- A battery charge of 50 % or more.

## Step 1: Check the files

Do this step for each file before you write it to the phone. Do not write a file that has a different hash.

1. Open a terminal in the folder with the backup files.
2. Calculate the SHA-256 hash of the file:
   - Linux: `sha256sum <file>`
   - macOS: `shasum -a 256 <file>`
   - Windows: `certutil -hashfile <file> SHA256`
3. Compare the result with the SHA-256 value in the table. All 64 characters must be the same.

<!-- if:has_backup -->
The commands for your files:

<!-- each:partition -->
- `sha256sum {{file}}` must show `{{sha256}}`.
<!-- end:partition -->
<!-- end:has_backup -->

## Step 2: Start the phone in fastboot mode

1. Connect the phone to the computer.
2. If the phone starts, run `adb reboot bootloader`.
3. If the phone does not start, turn it off. Then push and hold the power button and the volume down button until the fastboot screen shows.
4. Run `fastboot devices`. The serial number of your phone must show.

## Step 3: Write each partition

Write only the partitions in the table. Do not write any other partition.

1. Run `fastboot getvar current-slot`. Note the slot (`a` or `b`).
2. If a partition name in the table ends in `_a` or `_b`, use the name as it is. Make sure that it agrees with the slot.
3. Write each file to its partition:

<!-- if:no_backup -->
   `fastboot flash <partition> <file>`
<!-- end:no_backup -->
<!-- if:has_backup -->
<!-- each:partition -->
   - `fastboot flash {{partition}} {{file}}`
<!-- end:partition -->
<!-- end:has_backup -->

4. Make sure that each command shows `OKAY`. If a command shows `FAILED`, stop. Do not write the other files.
5. Run `fastboot reboot`.

If fastboot refuses a partition, your phone may need fastbootd. Run `fastboot reboot fastboot` and do step 3 again. If fastbootd also refuses it, read the EDL notes.

## Step 4: Check the modem

1. Wait two minutes after the phone starts.
2. Make sure that the phone shows a signal and that mobile data works.
3. Make a test call to a normal number. Do not call an emergency number to test.
4. Open NightJar. Make a new backup when the modem works again.

## EDL notes

Emergency download mode (EDL) is a Qualcomm recovery mode. It can write partitions when fastboot cannot.

- EDL needs the firehose programmer file for your exact phone model. Get it only from the OEM or its service center.
- A wrong programmer or a wrong partition can stop the phone permanently.
- Write only the partitions in the table, with the files from step 1.
- Many OEMs lock EDL. Then only a service center can use it.

If you are not sure, stop. Take the phone and the backup files to a service center.

## What this guide cannot do

- It cannot restore a partition that has no backup.
- It cannot repair a phone that does not start to fastboot mode or EDL.
- It cannot change the IMEI. NightJar never changes the IMEI.
