package sh.hnet.camera.media

/**
 * A cut of a picture whose gain map has one value per [block] × [block] pixels, moved inward onto the map's blocks: the map can only be cut at whole
 * values, so a cut starting between them left the map 1–3 pixels off the picture (20 Dec 2026: after D61's cut to the phone photo's frame, thin spires,
 * crosses and lettering showed a light fringe on one side and a dark one on the other on HDR screens).
 */
object BlockCrop {
    /** [x], [y], [width], [height] as given, each edge moved inward to the nearest multiple of [block] (x, y, width, height). */
    fun inward(x: Int, y: Int, width: Int, height: Int, block: Int = 4): IntArray {
        val left = ceilTo(x, block)
        val top = ceilTo(y, block)
        val right = (x + width) / block * block
        val bottom = (y + height) / block * block
        // A cut narrower than a block stays as it was (nothing sensible to align)
        if (right <= left || bottom <= top) return intArrayOf(x, y, width, height)
        return intArrayOf(left, top, right - left, bottom - top)
    }

    private fun ceilTo(v: Int, block: Int) = (v + block - 1) / block * block
}
