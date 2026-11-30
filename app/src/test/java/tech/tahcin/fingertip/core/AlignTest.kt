package tech.tahcin.fingertip.core

import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.random.Random

/**
 * A panel saved on the web (the whole sample photo squeezed to 160x90) must be found again in a portrait
 * 3:4 phone frame where it fills only part of the view.
 */
class AlignTest {
    private fun gray(img: BufferedImage): IntArray {
        val small = BufferedImage(REF_W, REF_H, BufferedImage.TYPE_INT_RGB)
        val g = small.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(img, 0, 0, REF_W, REF_H, null)
        g.dispose()
        return IntArray(REF_W * REF_H) {
            val c = Color(small.getRGB(it % REF_W, it / REF_W))
            (c.red * 3 + c.green * 6 + c.blue) / 10
        }
    }

    private fun phoneFrame(sample: BufferedImage, heightFrac: Double, cxFrac: Double, cyFrac: Double): Pair<BufferedImage, DoubleArray> {
        val fw = 960; val fh = 1280
        val frame = BufferedImage(fw, fh, BufferedImage.TYPE_INT_RGB)
        val g = frame.createGraphics()
        val rnd = Random(1)
        g.color = Color(70, 72, 78); g.fillRect(0, 0, fw, fh)
        repeat(40) { g.color = Color(60 + rnd.nextInt(40), 60 + rnd.nextInt(40), 60 + rnd.nextInt(40)); g.fillRect(rnd.nextInt(fw), rnd.nextInt(fh), 40, 6) }
        val ih = (fh * heightFrac).toInt()
        val iw = (sample.width * ih.toDouble() / sample.height).toInt()
        val x0 = (fw * cxFrac - iw / 2).toInt()
        val y0 = (fh * cyFrac - ih / 2).toInt()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.drawImage(sample, x0, y0, iw, ih, null)
        g.dispose()
        return frame to doubleArrayOf(x0.toDouble() / fw, y0.toDouble() / fh, iw.toDouble() / fw, ih.toDouble() / fh)
    }

    private fun check(heightFrac: Double, cx: Double, cy: Double) {
        val sample = ImageIO.read(javaClass.classLoader!!.getResource("microwave-sharp-r309.jpg"))
        val (frame, place) = phoneFrame(sample, heightFrac, cx, cy)
        val ref = gray(sample)
        val cur = gray(frame)
        val t0 = System.currentTimeMillis()
        val plain = align(ref, cur)
        val t1 = System.currentTimeMillis()
        val a = alignAcrossDevices(ref, cur)
        val wd = wideAlign(ref, cur)
        println("  wide only: conf=${"%.2f".format(wd.confidence)} sx=${"%.2f".format(wd.scale)} sy=${"%.2f".format(wd.scaleY)} tx=${"%.3f".format(wd.tx)} ty=${"%.3f".format(wd.ty)}; truth sx=${"%.2f".format(place[2])} sy=${"%.2f".format(place[3])}")
        val t2 = System.currentTimeMillis()
        // Error of three reference points after moving them.
        var worst = 0.0
        for ((u, v) in listOf(0.2 to 0.2, 0.5 to 0.5, 0.8 to 0.85)) {
            val b = moveBox(floatArrayOf(v.toFloat(), u.toFloat(), v.toFloat(), u.toFloat()), a)
            val ex = place[0] + u * place[2]
            val ey = place[1] + v * place[3]
            worst = maxOf(worst, abs(b[1] - ex), abs(b[0] - ey))
        }
        println("h=$heightFrac c=($cx,$cy) plain=${"%.2f".format(plain.confidence)} (${t1 - t0} ms) wide=${"%.2f".format(a.confidence)} sx=${"%.2f".format(a.scale)} sy=${"%.2f".format(a.scaleY)} (${t2 - t1} ms) worst error=${"%.3f".format(worst)}")
        assertTrue("worst error $worst", worst < 0.04)
    }

    @Test fun centred() = check(0.8, 0.5, 0.5)
    @Test fun smallerAndOffset() = check(0.6, 0.45, 0.55)
}
