package com.tunjicus.utsdpm.helpers

import com.tunjicus.utsdpm.models.Shift

// Keep the established numeric-then-alphabetical block order. A long or
// malformed label must reach review instead of failing integer conversion.
class BlockComparator : Comparator<Shift> {
  private fun content(block: String) = block.substringAfter('[').substringBefore(']')

  override fun compare(a: Shift, b: Shift): Int {
    val left = content(a.block)
    val right = content(b.block)
    val first = left.toLongOrNull()
    val second = right.toLongOrNull()
    val order = when {
      first != null && second != null -> first.compareTo(second)
      first != null -> -1
      second != null -> 1
      else -> left.compareTo(right)
    }
    return if (order != 0) order else a.shiftId.compareTo(b.shiftId)
  }
}
