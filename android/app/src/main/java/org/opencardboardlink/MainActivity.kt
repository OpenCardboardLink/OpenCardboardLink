package org.opencardboardlink

import android.app.Activity
import android.content.Context
import android.hardware.*
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.view.*

class MainActivity : Activity(), SensorEventListener {
    private lateinit var surface: GLSurfaceView
    private lateinit var renderer: VrRenderer
    private lateinit var sensors: SensorManager
    private var sensor: Sensor? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        sensors = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        sensor = sensors.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        renderer = VrRenderer(sensor != null) { runOnUiThread { finish() } }
        surface = GLSurfaceView(this)
        surface.setEGLContextClientVersion(2)
        surface.setRenderer(renderer)
        surface.setOnClickListener { renderer.recenter() }
        setContentView(surface)
    }

    override fun onResume() {
        super.onResume()
        surface.onResume()
        sensor?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST) }
    }

    override fun onPause() {
        sensors.unregisterListener(this)
        surface.onPause()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        @Suppress("DEPRECATION")
        if (hasFocus) window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode != KeyEvent.KEYCODE_VOLUME_UP) return super.onKeyDown(keyCode, event)
        renderer.recenter()
        return true
    }

    override fun onSensorChanged(event: SensorEvent) {
        val device = FloatArray(9)
        val screen = FloatArray(9)
        SensorManager.getRotationMatrixFromVector(device, event.values)
        @Suppress("DEPRECATION")
        val flipped = windowManager.defaultDisplay.rotation == Surface.ROTATION_270
        SensorManager.remapCoordinateSystem(
            device,
            if (flipped) SensorManager.AXIS_MINUS_Y else SensorManager.AXIS_Y,
            if (flipped) SensorManager.AXIS_X else SensorManager.AXIS_MINUS_X,
            screen
        )
        renderer.head = Pose.viewFromSensor(screen)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
