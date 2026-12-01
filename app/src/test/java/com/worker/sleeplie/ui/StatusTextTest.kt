package com.worker.sleeplie.ui

import com.worker.sleeplie.detector.PostureClass
import org.junit.Assert.assertEquals
import org.junit.Test

class StatusTextTest {

    @Test
    fun `posture label explains why counting runs or pauses or waits`() {
        assertEquals("누움", StatusText.postureLabel(PostureClass.LYING_STILL))
        assertEquals("움직임", StatusText.postureLabel(PostureClass.MOVING))
        assertEquals("수직", StatusText.postureLabel(PostureClass.UPRIGHT))
        assertEquals("미착용", StatusText.postureLabel(PostureClass.OFF_BODY))
        assertEquals("대기", StatusText.postureLabel(PostureClass.NO_DATA))
        assertEquals("-", StatusText.postureLabel(null))
    }
}
