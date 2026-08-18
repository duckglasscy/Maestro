/*
 *
 *  Copyright (c) 2022 mobile.dev inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 *
 */

package maestro

import kotlin.math.pow
import kotlin.math.sqrt

fun <T : Number> distance(
    fromX: T,
    fromY: T,
    toX: T,
    toY: T
): Float {
    return sqrt(
        (fromX.toDouble() - toX.toDouble()).pow(2.0) + (fromY.toDouble() - toY.toDouble()).pow(2.0)
    ).toFloat()
}

data class Point(
    val x: Int,
    val y: Int
) {

    fun distance(other: Point): Float {
        return distance(x, y, other.x, other.y)
    }

    companion object {
        fun parse(value: String): Point {
            val (x, y) = parseCoordinates(value)
            return Point(x, y)
        }

        fun parseCoordinates(value: String): Pair<Int, Int> {
            val parts = splitCoordinateParts(value)
            require(parts.size == 2) {
                "Expected two comma-separated coordinates. Found: $value"
            }
            return parseRoundedInt(parts[0]) to parseRoundedInt(parts[1])
        }

        fun parseCoordinatesOrNull(value: String): Pair<Int, Int>? {
            val parts = splitCoordinateParts(value)
            if (parts.size != 2) {
                return null
            }
            val x = parseRoundedIntOrNull(parts[0]) ?: return null
            val y = parseRoundedIntOrNull(parts[1]) ?: return null
            return x to y
        }

        fun parseRoundedInt(value: String): Int =
            parseRoundedIntOrNull(value)
                ?: throw NumberFormatException("Cannot parse number from: '$value'")

        fun parseRoundedLong(value: String): Long =
            parseRoundedLongOrNull(value)
                ?: throw NumberFormatException("Cannot parse number from: '$value'")

        fun parseRoundedIntOrNull(value: String): Int? =
            parseRoundedLongOrNull(value)?.toInt()

        fun parseRoundedLongOrNull(value: String): Long? {
            val cleaned = value.trim().replace("%", "").replace("_", "").trim()
            if (cleaned.isEmpty()) {
                return null
            }
            val number = cleaned.toDoubleOrNull() ?: return null
            return Math.round(number)
        }

        private fun splitCoordinateParts(value: String): List<String> =
            value.replace("%", "")
                .split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
    }
}
