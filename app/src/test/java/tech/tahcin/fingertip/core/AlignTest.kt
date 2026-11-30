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

    /** Handheld: the panel drifts a little between frames; track() must follow it, and lose it on a blank view. */
    @Test fun tracksSmallMovesAndNoticesLoss() {
        val sample = ImageIO.read(javaClass.classLoader!!.getResource("microwave-sharp-r309.jpg"))
        val (f0, p0) = phoneFrame(sample, 0.7, 0.5, 0.5)
        val (f1, p1) = phoneFrame(sample, 0.72, 0.53, 0.48)
        val ref = TrackRef(gray(f0))
        val a = track(ref, gray(f1), Alignment(1.0, 0.0, 0.0, 1.0), null)
        // A point at the panel's centre in frame 0 must land on the panel's centre in frame 1.
        val b = moveBox(floatArrayOf((p0[1] + p0[3] / 2).toFloat(), (p0[0] + p0[2] / 2).toFloat(), 0f, 0f), a)
        val ex = p1[0] + p1[2] / 2
        val ey = p1[1] + p1[3] / 2
        println("track conf=${"%.2f".format(a.confidence)} err x=${"%.3f".format(abs(b[1] - ex))} y=${"%.3f".format(abs(b[0] - ey))}")
        assertTrue(a.confidence > 0.5 && abs(b[1] - ex) < 0.02 && abs(b[0] - ey) < 0.02)
        val blank = BufferedImage(960, 1280, BufferedImage.TYPE_INT_RGB).also { val g = it.createGraphics(); g.color = Color(200, 190, 170); g.fillRect(0, 0, 960, 1280); g.color = Color(120, 110, 100); g.fillRect(100, 900, 700, 40); g.dispose() }
        val lost = track(ref, gray(blank), a, null)
        println("blank conf=${"%.2f".format(lost.confidence)}")
        assertTrue(lost.confidence < 0.35)
    }

    @Test fun spokenNamesAndProgrammeKeys() {
        println("spoken: [${spoken("Number 2")}] [${spoken("Start +30 Sec")}] q1=${quickIntent("defrost frozen chicken", listOf(Button("a", "Frozen Pizza", floatArrayOf(0f, 0f, 0.1f, 0.1f))))}")
        assertTrue(spoken("Number 2") == "2")
        assertTrue(spoken("Start +30 Sec") == "Start, plus 30 seconds")
        val keys = listOf(Button("a", "Frozen Pizza", floatArrayOf(0f, 0f, 0.1f, 0.1f)), Button("b", "Popcorn", floatArrayOf(0f, 0.2f, 0.1f, 0.3f)))
        assertTrue(quickIntent("defrost frozen chicken", keys) == null)
        assertTrue(quickIntent("make popcorn", keys)?.key?.label == "Popcorn")
        assertTrue(quickIntent("help me put bump dots on the keys", keys)?.intent == Intent.LABEL)
    }
}
