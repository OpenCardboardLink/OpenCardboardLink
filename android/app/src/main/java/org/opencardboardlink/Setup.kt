package org.opencardboardlink

/** First-run setup logic without Android dependencies, so it is unit tested. */

enum class SetupStep {
    WELCOME, ROOT, CONTROLLER, LAYOUT;
    fun previous(): SetupStep? = values().getOrNull(ordinal - 1)
}

enum class Root { CHECKING, GRANTED, MISSING }

/** Whether the output of `su -c id` shows a root shell. */
fun isRootId(output: String) = Regex("\\buid=0\\b").containsMatchIn(output)

const val HELPER = "org.opencardboardlink.Helper"

/** Identifies the installed build. A helper keeps running its old code when the app is updated. */
fun buildId(apk: String, modified: Long) = "$apk:$modified"

/** Whether /proc/<pid>/cmdline belongs to a helper, and not to the shell that started one. */
fun isHelper(cmdline: String) = HELPER in cmdline.split('\u0000')

/** The root step's message. An ADB-started helper can also open apps, but only on Android 8 and later. */
fun rootMessage(root: Root, helperConnected: Boolean, sdk: Int): String = when {
    root == Root.GRANTED -> "Root is granted.\nApps can be opened in VR."
    helperConnected && sdk >= 26 -> "Root is not granted, but the helper is running.\nApps can be opened in VR while it runs."
    root == Root.CHECKING -> "Checking for root. Accept the prompt on the phone.\n" +
        "Until this phone is rooted, opening any app in VR is broken."
    else -> "Root is not granted.\nUntil this phone is rooted, opening any app in VR is broken.\n" +
        "The browser and menus still work."
}
