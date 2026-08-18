package maestro

import com.google.common.truth.Truth.assertThat
import com.google.gson.Gson
import org.junit.jupiter.api.Test

/**
 * Maestro Cloud uses Gson for serialization. This test ensures that Point class
 * can be deserialized correctly.
 *
 * See https://github.com/mobile-dev-inc/maestro/pull/627
 */
internal class PointTest {

    @Test
    internal fun `Deserialize Point`() {
        // Given
        val json = """
            {
                "x": 1,
                "y": 2
            }
        """.trimIndent()

        // When
        val point = Gson().fromJson(json, Point::class.java)

        // Then
        assertThat(point).isEqualTo(Point(1, 2))
    }

    @Test
    internal fun `parseCoordinates accepts integers decimals and percents`() {
        assertThat(Point.parseCoordinates("10, 20")).isEqualTo(10 to 20)
        assertThat(Point.parseCoordinates("10%, 20%")).isEqualTo(10 to 20)
        assertThat(Point.parseCoordinates("17.9966%, 50.4%")).isEqualTo(18 to 50)
        assertThat(Point.parseCoordinates("10.2, 10.8")).isEqualTo(10 to 11)
        assertThat(Point.parse(" 17.5% , 82.4% ")).isEqualTo(Point(18, 82))
        assertThat(Point.parseRoundedLong("3000.6")).isEqualTo(3001L)
        assertThat(Point.parseRoundedInt("17.9966%")).isEqualTo(18)
    }
}
