package org.opencardboardlink

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * What Android starts when a PC with the PC client is connected and the user agrees, which also gives the permission to use it.
 * It has no screen of its own. If VR runs it only looks at the cable, so that nothing moves in front of VR, and otherwise it opens VR.
 */
class PcAttached : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (MainActivity.current?.pcAttached() != true)
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }
}
