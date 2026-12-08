package com.videopreview.ui

import android.content.Context
import android.view.MotionEvent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TransformCropGestureTest {

    @Test
    fun twoFingerScaleChangesContentMatrix() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val view = TransformCropView(context)
        view.layout(0, 0, 800, 1400)
        var before: FloatArray? = null
        var after: FloatArray? = null
        view.onMatrixChanged = { matrix ->
            if (before == null) before = matrix else after = matrix
        }
        view.setVideoSize(1080, 1920, 800, 1400)

        val downTime = android.os.SystemClock.uptimeMillis()
        fun event(action: Int, x0: Float, y0: Float, x1: Float, y1: Float): MotionEvent {
            val props = arrayOf(
                MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
                MotionEvent.PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER },
            )
            val coords = arrayOf(
                MotionEvent.PointerCoords().apply { x = x0; y = y0; pressure = 1f; size = 1f },
                MotionEvent.PointerCoords().apply { x = x1; y = y1; pressure = 1f; size = 1f },
            )
            return MotionEvent.obtain(
                downTime, downTime, action, 2, props, coords,
                0, 0, 1f, 1f, 0, 0, 0, 0,
            )
        }

        view.onTouchEvent(event(MotionEvent.ACTION_DOWN, 300f, 600f, 300f, 600f))
        view.onTouchEvent(event(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 300f, 600f, 500f, 900f))
        view.onTouchEvent(event(MotionEvent.ACTION_MOVE, 150f, 350f, 650f, 1150f))

        assertTrue(before != null)
        assertTrue(after != null)
        assertNotEquals(before!![0], after!![0])
    }
}
