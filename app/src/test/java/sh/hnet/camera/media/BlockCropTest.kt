package sh.hnet.camera.media

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class BlockCropTest {
    @Test
    fun edgesMoveInwardOntoTheMapsBlocks() {
        // 298..3702 × 250..2803 (the D61 frame with the aspect) becomes 300..3700 × 252..2800
        assertArrayEquals(intArrayOf(300, 252, 3400, 2548), BlockCrop.inward(298, 250, 3404, 2553))
        // Already on the blocks: unchanged
        assertArrayEquals(intArrayOf(0, 0, 4064, 3056), BlockCrop.inward(0, 0, 4064, 3056))
        // Narrower than a block: as given
        assertArrayEquals(intArrayOf(5, 5, 2, 2), BlockCrop.inward(5, 5, 2, 2))
    }
}
