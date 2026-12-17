package app.safesky.network.android

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

// The background diagnostic (API specification 4.8): the importance of the process as the tests script it;
// no Android class runs here (the constants of RunningAppProcessInfo are compile time values).
class BackgroundCheckTest {
    private var importance = 100 // IMPORTANCE_FOREGROUND: the app is visible
    private val check = BackgroundCheck { importance }

    @Test
    fun `a visible app or a foreground service says nothing`() {
        assertNull(check())
        importance = 125 // IMPORTANCE_FOREGROUND_SERVICE
        assertNull(check())
    }

    @Test
    fun `the background without a foreground service warns once per stay`() {
        importance = 400 // IMPORTANCE_CACHED: in the background, nothing keeps the process alive
        assertEquals(BackgroundCheck.MESSAGE, check())
        assertNull(check(), "the second position of the same stay says nothing")
        assertNull(check())
        importance = 100
        assertNull(check(), "back in the foreground: nothing to say, and the next stay warns again")
        importance = 230 // IMPORTANCE_PERCEPTIBLE is still above a foreground service
        assertEquals(BackgroundCheck.MESSAGE, check())
        assertNull(check())
    }
}
