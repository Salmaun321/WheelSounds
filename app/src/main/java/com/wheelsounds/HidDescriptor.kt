package com.wheelsounds

/** Minimal HID report descriptor parser: extracts buttons, axes and hat switches from Input items. */
object HidDescriptor {
    const val BUTTON = 0
    const val AXIS = 1
    const val HAT = 2

    class Field(
        val kind: Int, val usage: Int, val reportId: Int,
        val bitOffset: Int, val bitSize: Int, val min: Int, val max: Int,
    )

    class Parsed(val fields: List<Field>, val usesIds: Boolean)

    private fun signExtend(v: Long, bits: Int): Int =
        if (bits in 1..31 && ((v shr (bits - 1)) and 1L) == 1L) (v - (1L shl bits)).toInt() else v.toInt()

    fun parse(d: ByteArray): Parsed {
        val fields = ArrayList<Field>()
        var usagePage = 0
        var lmin = 0
        var lmaxU = 0L
        var lmaxBits = 0
        var size = 0
        var count = 0
        var rid = 0
        var usesIds = false
        val usages = ArrayList<Int>()
        var umin = -1
        var umax = -1
        val offsets = HashMap<Int, Int>()
        var i = 0
        while (i < d.size) {
            val b = d[i].toInt() and 0xFF
            if (b == 0xFE) {   // long item: skip
                val len = if (i + 1 < d.size) d[i + 1].toInt() and 0xFF else 0
                i += 3 + len
                continue
            }
            val sz = if ((b and 3) == 3) 4 else (b and 3)
            val type = (b shr 2) and 3
            val tag = b shr 4
            var u = 0L
            for (k in 0 until sz) {
                if (i + 1 + k < d.size) u = u or ((d[i + 1 + k].toLong() and 0xFF) shl (8 * k))
            }
            i += 1 + sz

            if (type == 1) {            // global items
                when (tag) {
                    0 -> usagePage = u.toInt()
                    1 -> lmin = signExtend(u, sz * 8)
                    2 -> { lmaxU = u; lmaxBits = sz * 8 }
                    7 -> size = u.toInt()
                    8 -> { rid = u.toInt(); usesIds = true }
                    9 -> count = u.toInt()
                }
            } else if (type == 2) {     // local items
                when (tag) {
                    0 -> usages.add(if (sz == 4) (u and 0xFFFF).toInt() else u.toInt())
                    1 -> umin = u.toInt()
                    2 -> umax = u.toInt()
                }
            } else if (type == 0) {     // main items
                if (tag == 8) {         // Input
                    val flags = u.toInt()
                    val constant = (flags and 1) != 0
                    val variable = (flags and 2) != 0
                    val off = offsets[rid] ?: 0
                    if (!constant && variable && size > 0) {
                        val list: List<Int> =
                            if (usages.isNotEmpty()) usages.toList()
                            else if (umin >= 0 && umax >= umin) (umin..umax).toList()
                            else emptyList()
                        val lmax = if (lmin < 0) signExtend(lmaxU, lmaxBits) else lmaxU.toInt()
                        for (n in 0 until count) {
                            val usage = list.getOrNull(n) ?: list.lastOrNull() ?: continue
                            val kind = when {
                                usagePage == 0x09 -> BUTTON
                                usagePage == 0x01 && usage in 0x30..0x38 -> AXIS
                                usagePage == 0x01 && usage == 0x39 -> HAT
                                else -> -1
                            }
                            if (kind >= 0) fields.add(Field(kind, usage, rid, off + n * size, size, lmin, lmax))
                        }
                    }
                    offsets[rid] = off + size * count
                }
                usages.clear(); umin = -1; umax = -1
            }
        }
        return Parsed(fields, usesIds)
    }
}
