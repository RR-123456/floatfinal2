package com.pragon.mobile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import org.json.JSONArray
import org.json.JSONObject

/**
 * v37: eyes and fingers for Pragon Live (the Gemini API voice session).
 *
 * The live socket only carries audio, so Gemini could not see the phone. Now, when you say "view my screen" (or ask
 * anything about what is on it), Gemini calls [view_screen]: Pragon takes a screenshot, sends it into the live session as
 * a picture and also hands Gemini a numbered list of the buttons, boxes and switches on the screen.
 *
 * Clicking is made accurate in three ways, in this order of preference:
 *   1. click_element(id): the numbers come from the phone's own accessibility tree (real bounds), so the tap lands on the
 *      middle of that exact item. When view_screen is called with marks=true the screenshot also has the same numbers
 *      drawn on it, so Gemini can match what it SEES to a number.
 *   2. tap_screen(x, y): for things that are not in the list (a spot in a photo, a game, a map). x and y are 0..1000 across
 *      the screenshot (0,0 top-left, 1000,1000 bottom-right), which is Gemini's own pointing scale, so the screenshot's
 *      size does not matter; Pragon converts to real pixels using the size of the screenshot it took.
 *   3. A tap is refused when the screenshot is older than 20 s, the screen turned, or another app came to the front,
 *      so Gemini never taps on a picture of a screen that is gone.
 *
 * Safety (the same switches as the rest of Pragon):
 *   - needs "Let Pragon read my screen" (Settings > Security) and the accessibility service;
 *   - nothing is sent while a password box is visible;
 *   - Assistant mode can look but not tap; Master and Agent mode can tap;
 *   - the picture goes only into the live Gemini socket, which already passes the Privacy Shield.
 *
 * Not compiled or run in the build sandbox (no Android SDK there). See CHANGES_v37.md for the on-phone checklist.
 */
object LiveScreen {

    val NAMES = setOf("view_screen", "tap_screen", "click_element")
    private val TAPS = setOf("tap_screen", "click_element")

    /** [image] is a base64 JPEG to send into the live session before the tool answer, or null. */
    class Out(val ok: Boolean, val msg: String, val image: String? = null)

    private class Snap(
        val w: Int, val h: Int, val orient: Int, val pkg: String?, val els: List<PragonAccessibilityService.El>, val at: Long,
    )

    @Volatile private var last: Snap? = null
    private const val FRESH_MS = 20_000L

    // ───────────────────────────── declarations ─────────────────────────────

    fun decls(mode: PMode): List<JSONObject> {
        fun prop(type: String, d: String) = JSONObject().put("type", type).put("description", d)
        val out = ArrayList<JSONObject>()
        out.add(JSONObject().put("name", "view_screen").put("description",
            "Look at the user's phone screen right now. Takes a screenshot that you will see as a picture, plus a numbered list of the buttons, boxes and switches on it. " +
                "Call it whenever the user says view my screen, look at my screen, what is on my screen, read this, what am I looking at, or asks anything about what is on the phone screen, " +
                "and before you tap anything. Never guess what is on the screen without calling it.")
            .put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject()
                .put("marks", prop("BOOLEAN", "true to draw the item numbers on the picture. Use true when you are about to tap something."))
                .put("question", prop("STRING", "Optional: what the user wants to know about the screen.")))))
        if (mode != PMode.ASSISTANT) {
            out.add(JSONObject().put("name", "click_element").put("description",
                "Tap one numbered item from the latest view_screen. This is the accurate way to click: use it whenever the item is in the list.")
                .put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject()
                    .put("id", prop("INTEGER", "The item number from view_screen."))
                    .put("kind", prop("STRING", "tap (default), double or long.")))
                    .put("required", JSONArray().put("id"))))
            out.add(JSONObject().put("name", "tap_screen").put("description",
                "Tap a spot on the screen when it is NOT in the numbered list (a place in a photo, a map, a game). x and y are from 0 to 1000 across the screenshot you were shown: " +
                    "0,0 is the top-left corner, 1000,1000 the bottom-right, 500,500 the middle. Aim at the centre of the thing.")
                .put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject()
                    .put("x", prop("INTEGER", "0 to 1000, left to right."))
                    .put("y", prop("INTEGER", "0 to 1000, top to bottom."))
                    .put("kind", prop("STRING", "tap (default), double or long.")))
                    .put("required", JSONArray().put("x").put("y"))))
        }
        return out
    }

    // ───────────────────────────── running ─────────────────────────────

    fun run(ctx: Context, name: String, args: JSONObject, mode: PMode): Out {
        if (!Guard.screenReadingOn(ctx))
            return Out(false, "I'm not allowed to look at the screen. Tell the user to turn on \"Let Pragon read my screen\" in Pragon Settings, Security.")
        val svc = PragonAccessibilityService.instance
            ?: return Out(false, "The Pragon accessibility service is off. Tell the user to turn it on in Android Accessibility settings.")
        if (name in TAPS && mode == PMode.ASSISTANT)
            return Out(false, "Assistant mode can only talk. The user can say master mode or agent mode first.")
        return try {
            when (name) {
                "view_screen" -> view(ctx, svc, args)
                "click_element" -> clickElement(svc, args)
                "tap_screen" -> tapScreen(svc, args)
                else -> Out(false, "Unknown tool '$name'.")
            }
        } catch (e: Throwable) {
            Out(false, "That failed: " + (e.message ?: e.javaClass.simpleName))
        }
    }

    private fun flag(a: JSONObject, k: String): Boolean = a.opt(k)?.toString().equals("true", ignoreCase = true)

    /** Android allows about one screenshot a second, so a refused one is retried once. */
    private fun shot(svc: PragonAccessibilityService): Bitmap? {
        svc.screenshot()?.let { return it }
        try { Thread.sleep(1100) } catch (e: InterruptedException) { return null }
        return svc.screenshot()
    }

    private fun view(ctx: Context, svc: PragonAccessibilityService, args: JSONObject): Out {
        if (svc.passwordVisible())
            return Out(false, "A password box is on the screen, so I won't look at it. Tell the user to move away from it and ask again.")
        val marks = flag(args, "marks")
        val bmp = shot(svc)
        val els = try { svc.elements(45) } catch (e: Throwable) { emptyList() }
        val txt = try { AccessFeatures.Screen.dump(svc, ctx.packageName, 2200) } catch (e: Throwable) { null }.orEmpty()

        if (bmp == null) {
            last = null
            if (txt.isBlank() && els.isEmpty())
                return Out(false, "I couldn't get the screen. It may be a protected screen (banking, video), or Android didn't allow a screenshot. Tell the user.")
            return Out(true, "No picture this time (Android refused the screenshot), but this is the text on the screen:\n$txt\nTapping is not possible without a picture; ask the user to try again.")
        }

        val orient = svc.resources.configuration.orientation
        last = Snap(bmp.width, bmp.height, orient, svc.foregroundPackage(), els, System.currentTimeMillis())

        val jpeg = toJpeg(if (marks && els.isNotEmpty()) markUp(bmp, els) else bmp)
        val sb = StringBuilder()
        sb.append("The screenshot was just sent to you as a picture: look at it now. ")
        if (marks && els.isNotEmpty()) sb.append("Numbered boxes are drawn on it; the numbers match the list below. ")
        sb.append("Screen ${bmp.width}x${bmp.height}.\n")
        if (els.isNotEmpty()) {
            sb.append("ITEMS (number: name, kind, centre as x,y on the 0-1000 scale):\n")
            for (e in els) {
                val cx = (e.rect.exactCenterX() / bmp.width * 1000).toInt().coerceIn(0, 1000)
                val cy = (e.rect.exactCenterY() / bmp.height * 1000).toInt().coerceIn(0, 1000)
                sb.append(e.id).append(": ").append(e.label).append(", ").append(e.kind).append(", ").append(cx).append(',').append(cy).append('\n')
            }
        } else sb.append("No tappable items were reported; use tap_screen with what you see.\n")
        if (txt.isNotBlank()) sb.append("TEXT ON SCREEN:\n").append(txt.take(1800)).append('\n')
        val q = args.optString("question").trim()
        if (q.isNotEmpty()) sb.append("The user's question: ").append(q).append('\n')
        sb.append("Answer in plain spoken sentences. To click, prefer click_element with the item number.")
        return Out(true, sb.toString(), jpeg)
    }

    private fun check(svc: PragonAccessibilityService): Pair<Snap?, String?> {
        val s = last ?: return null to "Call view_screen first, so I know where things are."
        if (System.currentTimeMillis() - s.at > FRESH_MS) return null to "That screenshot is too old. Call view_screen again first."
        if (svc.resources.configuration.orientation != s.orient) return null to "The screen turned since the screenshot. Call view_screen again first."
        val now = svc.foregroundPackage()
        if (now != null && s.pkg != null && now != s.pkg) return null to "A different app is on the screen now. Call view_screen again first."
        return s to null
    }

    private fun press(svc: PragonAccessibilityService, x: Float, y: Float, kind: String): Boolean {
        return when (kind.lowercase()) {
            "double", "double_tap", "double_click" -> {
                val a = svc.tapAt(x, y)
                try { Thread.sleep(110) } catch (e: InterruptedException) { }
                val b = svc.tapAt(x, y)
                a && b
            }
            "long", "long_press", "hold" -> svc.tapAt(x, y, 750)
            else -> svc.tapAt(x, y)
        }
    }

    private fun clickElement(svc: PragonAccessibilityService, args: JSONObject): Out {
        val (s, err) = check(svc)
        if (s == null) return Out(false, err ?: "Call view_screen first.")
        val id = args.optDouble("id", -1.0).toInt()
        val e = s.els.firstOrNull { it.id == id }
            ?: return Out(false, "There is no item number $id in the latest list. Use a number from view_screen, or tap_screen.")
        val ok = press(svc, e.rect.exactCenterX(), e.rect.exactCenterY(), args.optString("kind", "tap"))
        try { Thread.sleep(500) } catch (x: InterruptedException) { }
        return if (ok) Out(true, "Tapped item $id (${e.label}). If the screen changed, call view_screen again before the next tap.")
        else Out(false, "Android didn't perform the tap on item $id. Say so and offer to try again.")
    }

    private fun tapScreen(svc: PragonAccessibilityService, args: JSONObject): Out {
        val (s, err) = check(svc)
        if (s == null) return Out(false, err ?: "Call view_screen first.")
        val x = args.optDouble("x", -1.0)
        val y = args.optDouble("y", -1.0)
        if (x < 0 || y < 0 || x > 1000 || y > 1000)
            return Out(false, "x and y must be between 0 and 1000 (0,0 top-left, 1000,1000 bottom-right).")
        val px = (x / 1000.0 * s.w).toFloat().coerceIn(0f, (s.w - 1).toFloat())
        val py = (y / 1000.0 * s.h).toFloat().coerceIn(0f, (s.h - 1).toFloat())
        val ok = press(svc, px, py, args.optString("kind", "tap"))
        try { Thread.sleep(500) } catch (e: InterruptedException) { }
        return if (ok) Out(true, "Tapped at ${x.toInt()},${y.toInt()}. If the screen changed, call view_screen again before the next tap.")
        else Out(false, "Android didn't perform the tap. Say so and offer to try again.")
    }

    // ───────────────────────────── picture ─────────────────────────────

    private fun toJpeg(bmp: Bitmap): String {
        val maxSide = 1280
        val scale = maxSide.toFloat() / maxOf(bmp.width, bmp.height)
        val small = if (scale < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true) else bmp
        val bos = java.io.ByteArrayOutputStream()
        small.compress(Bitmap.CompressFormat.JPEG, 72, bos)
        return android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP)
    }

    /** A copy of the screenshot with a coloured box and a number on every item in the list (the numbers are the ids). */
    private fun markUp(src: Bitmap, els: List<PragonAccessibilityService.El>): Bitmap {
        val bmp = src.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(bmp)
        val u = maxOf(bmp.width, bmp.height) / 1000f
        val box = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = maxOf(2f, 2.2f * u) }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); textSize = 15f * u; typeface = Typeface.DEFAULT_BOLD }
        val colors = intArrayOf(0xFFE53935.toInt(), 0xFF1E88E5.toInt(), 0xFF43A047.toInt(), 0xFFFB8C00.toInt(), 0xFF8E24AA.toInt(), 0xFF00ACC1.toInt())
        for (e in els) {
            val col = colors[e.id % colors.size]
            box.color = col; fill.color = col
            c.drawRect(e.rect, box)
            val s = e.id.toString()
            val pad = 3f * u
            val tw = tp.measureText(s)
            val th = tp.textSize
            val left = e.rect.left.toFloat().coerceIn(0f, maxOf(0f, bmp.width - tw - 2 * pad))
            val top = e.rect.top.toFloat().coerceIn(0f, maxOf(0f, bmp.height - th - 2 * pad))
            c.drawRect(left, top, left + tw + 2 * pad, top + th + 2 * pad, fill)
            c.drawText(s, left + pad, top + th + pad - tp.descent(), tp)
        }
        return bmp
    }
}
