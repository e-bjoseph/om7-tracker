package com.lochan.omtracker

import com.lochan.omtracker.tracking.CloseUp
import com.lochan.omtracker.tracking.Det
import com.lochan.omtracker.tracking.NRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloseUpTest {
    // Like the selfie screenshots: the "person" box fills the frame, the face sits off to one side near its top.
    private val bigPerson = NRect(0.03f, 0.30f, 0.98f, 1.0f)
    private val face = Det(NRect(0.70f, 0.35f, 0.98f, 0.55f), "face", 0.9f)

    @Test
    fun closeUpMeansSelfieCameraOrAFrameFillingBox() {
        assertTrue(CloseUp.isCloseUp(NRect(0.4f, 0.3f, 0.6f, 0.7f), selfie = true))
        assertTrue(CloseUp.isCloseUp(bigPerson, selfie = false))
        assertFalse(CloseUp.isCloseUp(NRect(0.35f, 0.2f, 0.65f, 0.8f), selfie = false))
    }

    @Test
    fun picksTheFaceInTheUpperPartOfTheBody() {
        assertEquals(face, CloseUp.faceOf(bigPerson, listOf(face)))
        // A face low in the frame (someone else's, or a photo on a T-shirt) isn't this person's.
        assertNull(CloseUp.faceOf(bigPerson, listOf(Det(NRect(0.2f, 0.85f, 0.3f, 0.95f), "face", 0.9f))))
        // A tiny face is too far away to follow well.
        assertNull(CloseUp.faceOf(bigPerson, listOf(Det(NRect(0.5f, 0.4f, 0.52f, 0.43f), "face", 0.9f))))
        // Two faces: the bigger (nearer) one wins.
        val small = Det(NRect(0.1f, 0.35f, 0.2f, 0.45f), "face", 0.95f)
        assertEquals(face, CloseUp.faceOf(bigPerson, listOf(small, face)))
    }

    @Test
    fun findsTheBodyAFaceBelongsTo() {
        val other = Det(NRect(0.0f, 0.2f, 0.4f, 1.0f), "person", 0.9f)
        val mine = Det(NRect(0.55f, 0.3f, 1.0f, 1.0f), "person", 0.8f)
        assertEquals(mine, CloseUp.bodyOf(face.box, listOf(other, mine)))
        assertNull(CloseUp.bodyOf(face.box, listOf(other)))
    }

    @Test
    fun aimLeansTowardACutOffSide() {
        val cutLeft = NRect(0.0f, 0.3f, 0.6f, 1.0f)
        assertTrue(CloseUp.personAimX(cutLeft) < cutLeft.cx)
        val cutRight = NRect(0.4f, 0.3f, 1.0f, 1.0f)
        assertTrue(CloseUp.personAimX(cutRight) > cutRight.cx)
        val whole = NRect(0.3f, 0.2f, 0.7f, 0.9f)
        assertEquals(whole.cx, CloseUp.personAimX(whole), 1e-6f)
        val both = NRect(0.0f, 0.2f, 1.0f, 1.0f)
        assertEquals(both.cx, CloseUp.personAimX(both), 1e-6f)
    }
}
