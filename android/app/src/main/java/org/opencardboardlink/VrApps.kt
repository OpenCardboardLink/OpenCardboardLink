package org.opencardboardlink

/** Which apps draw their own VR, and when to return from one. No Android dependencies, so it is unit tested. */
object VrApps {
    /** Categories of an activity that starts an app in VR: Cardboard, Daydream, Gear VR and OpenXR. */
    val CATEGORIES = listOf(
        "com.google.intent.category.CARDBOARD", "com.google.intent.category.DAYDREAM",
        "com.oculus.intent.category.VR", "org.khronos.openxr.intent.category.IMMERSIVE_HMD",
    )
    private val FEATURES = setOf(
        "android.software.vr.mode", "android.hardware.vr.high_performance", "android.hardware.vr.headtracking",
    )
    private const val GEAR_VR = "com.samsung.android.vr.application.mode"

    /**
     * Whether a manifest without any of the [CATEGORIES] still says that the app is for VR.
     *
     * @param required features the app cannot run without. An app that only can use VR lists them as optional.
     * @param metaData names of the application's meta-data
     */
    fun declared(required: Collection<String>, metaData: Collection<String>) =
        required.any { it in FEATURES } || GEAR_VR in metaData

    /** Whether a line for the app, such as "B ds:PS", is a button that leaves a VR app. [bound] are the user's own. */
    fun leaves(line: String, bound: Set<String>): Boolean {
        val token = line.removePrefix("B ")
        if (token == line) return false
        // 316 is BTN_MODE, the Home button of a Joy-Con or Pro Controller with either driver.
        // Other gamepads have Android's code for it.
        return token == DualSense.token(DualSense.Button.PS) || token.endsWith(":1:316:1") || token == "k:110" || token in bound
    }

    /** Tells from the app in front of the phone's screen when a VR app has closed or the phone's Home was pressed. */
    class Watch(private val vr: String, private val homes: Set<String>) {
        private var seen = false
        private var gone = 0

        /** [front] is null if unknown, and [millis] counts from the launch. Returns true when VR should come back. */
        fun ended(front: String?, millis: Long): Boolean {
            if (front == null) return false
            if (front != vr && front !in homes) { seen = true; gone = 0; return false }
            // Between two of its screens an app can be gone for a moment, and a slow one takes a while to appear.
            gone++
            return if (seen) gone > 1 else millis > START_MILLIS
        }
    }

    private const val START_MILLIS = 10_000L
}
