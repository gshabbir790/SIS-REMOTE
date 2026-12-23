package com.gshabbir.sisassistant

/** Built-in guidebook. Plain text bundled in the app, so it works with no internet. English only. */
class Chapter(val title: String, val icon: String, val intro: String, val steps: List<String>)

object Guide {
    val chapters: List<Chapter> = listOf(
        Chapter(
            "Getting started", "play",
            "SIS Assistant enters Monthly Test and SBA marks into the Punjab SIS app for you, student by student, using the marks in a CSV file.",
            listOf(
                "Install the app and open it. A short setup guide walks you through everything.",
                "Wait for the administrator to approve this tablet.",
                "Turn on the SIS Assistant Accessibility service.",
                "Import the CSV file for Monthly Test or SBA.",
                "Start a job from the dashboard (or from the panel on this tablet if the administrator allows it).",
                "Keep the tablet unlocked and the screen on while a job runs."
            )
        ),
        Chapter(
            "Administrator approval", "shield",
            "Every tablet must be approved by the administrator before it can process marks or import data.",
            listOf(
                "A new tablet shows \"Waiting for Administrator Approval\" together with its Device ID.",
                "Send the Device ID to your administrator.",
                "When the administrator approves, tap Check Access Status. The app unlocks by itself within a short time.",
                "The administrator decides which features each tablet may use. A feature that is not allowed is hidden.",
                "If the screen says Locked or Revoked, only the administrator can restore access."
            )
        ),
        Chapter(
            "Accessibility setup", "person",
            "SIS Assistant uses Android's Accessibility service to tap and type in the SIS app for you. Android requires you to approve this yourself.",
            listOf(
                "Tap Enable Accessibility. Android Settings opens.",
                "Find SIS Assistant in the list (it may be under Installed apps or Downloaded services; menus differ between brands).",
                "Turn the switch ON and confirm the Android question.",
                "Go back to SIS Assistant. The step turns green when Android confirms the service is running.",
                "If it turns off later, open the app and follow the same steps again.",
                "The app can never turn Accessibility on by itself, and it never approves Android's permission dialog for you."
            )
        ),
        Chapter(
            "Remote live uploads", "wifi",
            "Allows the administrator to start LIVE uploads (real saving of marks) from the dashboard.",
            listOf(
                "The administrator must allow this feature for your tablet. If it says Disabled by administrator, you cannot switch it on.",
                "When it is allowed, tap Remote live uploads in Settings and confirm.",
                "Turn it ON only while you are present and the SIS app is ready.",
                "A Dry Run never needs this switch because it saves nothing.",
                "You can turn it OFF at any time."
            )
        ),
        Chapter(
            "Monthly Test CSV import", "import",
            "The CSV file tells the app which students to find and which marks to enter.",
            listOf(
                "Tap Import Monthly Test CSV and pick the file.",
                "Columns 1 to 8 must be: roll, name_form, father_form, form_b, section, name_sis, father_sis, group.",
                "After them, add one column per subject, named like the subject in SIS.",
                "Write A for absent. Leave a cell empty to skip that subject.",
                "The app tells you how many students were imported. Importing again replaces the previous file; saved progress for the same Form-B numbers is kept.",
                "If the button is missing, the administrator has not allowed Monthly Test imports for this tablet."
            )
        ),
        Chapter(
            "SBA CSV import", "import",
            "SBA works like Monthly Test but has its own file and three terms.",
            listOf(
                "Tap Import SBA CSV and pick the file. Use the same first 8 columns as above.",
                "Put only one term's marks in a file at a time.",
                "Choose the term (1st, 2nd or Final) when you start the job. The app never switches terms by itself.",
                "Progress is kept separately for each term."
            )
        ),
        Chapter(
            "Starting a job", "play",
            "A job processes every student in the CSV one by one.",
            listOf(
                "Run a Dry Run first. It fills each student but never saves anything.",
                "Then start the real job. The administrator can start it from the dashboard, or you can use the panel if local control is allowed.",
                "SIS Assistant opens the SIS app, goes to Students and then Search Students by itself. Make sure you are logged in to SIS.",
                "Keep the screen on and do not use the tablet until the job finishes.",
                "Students whose marks are already in SIS are recognised and not entered twice."
            )
        ),
        Chapter(
            "Monitoring progress", "pulse",
            "The Live Progress screen shows what is happening right now.",
            listOf(
                "The bar shows how many students are done.",
                "You see the current student, the step being performed (searching, entering, saving, verifying) and the counts: successful, already entered, failed, skipped and remaining.",
                "The administrator sees the same numbers live on the dashboard.",
                "Numbers come from real results. Nothing is estimated except the time remaining."
            )
        ),
        Chapter(
            "Pausing and stopping", "pause",
            "You stay in control of a running job.",
            listOf(
                "Pause: the job finishes the student it is on, then waits. Resume continues with the next student.",
                "Stop: ends the job. Everything already confirmed stays saved. A stopped job is not counted as a failure.",
                "To run again, start the job again: finished students are skipped automatically.",
                "A job also stops by itself if the screen locks, Accessibility is turned off, or the administrator locks the tablet. The reason is shown."
            )
        ),
        Chapter(
            "Saving reports", "report",
            "Reports list what was entered for each tab.",
            listOf(
                "Open Reports and tap Save report.",
                "Choose Monthly Test or an SBA term.",
                "The file is saved in the Downloads folder, inside SISHelper.",
                "If Save report is missing, the administrator has not allowed reports for this tablet."
            )
        ),
        Chapter(
            "Understanding errors", "stop",
            "When a student cannot be entered, the app records the reason and moves on.",
            listOf(
                "Name or Form-B mismatch: the student in SIS is different from the CSV. Check the CSV.",
                "Student not found: the Form-B number is not in this school's SIS list.",
                "Invalid mark: a mark is above the maximum or not a number.",
                "Existing value, Overwrite is OFF: SIS already has a different mark and overwriting was not allowed.",
                "Safety stop: the app could not confirm which SIS screen it was on, so it stopped instead of guessing.",
                "Interrupted: the screen was locked, Accessibility was turned off, or the administrator locked the device. This is not a student failure.",
                "Three failures in a row stop the job so you can look at the problem."
            )
        ),
        Chapter(
            "Device lock and reactivation", "lock",
            "The administrator can lock or revoke a tablet at any time.",
            listOf(
                "A locked tablet shows the Device Access Locked screen. No controls are available and any running job is stopped safely.",
                "Saved progress is kept.",
                "Only the administrator can reactivate it. Reactivation keeps the permissions the administrator had set.",
                "A tablet that stays offline too long must connect to the internet to confirm its authorization again. Tap Check Access Status.",
                "If the administrator deletes the tablet, it must be approved again as a new device."
            )
        ),
        Chapter(
            "Frequently asked questions", "book",
            "Quick answers.",
            listOf(
                "Why is a button missing? The administrator controls which features each tablet can use.",
                "Why did my job stop? Open Live Progress: it shows the reason, for example screen locked or locked by the administrator.",
                "Can I use the tablet while a job runs? No. Touching the screen can disturb the SIS app.",
                "Will marks be entered twice? No. Students already saved are recognised and skipped.",
                "Does it work without internet? The SIS app needs its own internet connection to save marks; a slow connection only makes each step wait longer. Reporting to the dashboard resumes when internet returns.",
                "Who sees my students' names? Student names stay on this tablet. The dashboard only receives counts, row numbers and result codes."
            )
        )
    )
}
