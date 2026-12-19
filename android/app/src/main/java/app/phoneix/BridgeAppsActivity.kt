package app.phoneix

import android.app.Activity
import android.app.AlertDialog
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Uygulama köprüsü izinleri: izinli uygulamaları listeler/kaldırır, reddedilenleri sıfırlar. */
class BridgeAppsActivity : Activity() {
    private lateinit var allowedBox: LinearLayout
    private lateinit var deniedCard: LinearLayout
    private lateinit var deniedBox: LinearLayout

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); Ui.init(this)
        val frame = FrameLayout(this)
        frame.addView(AuroraView(this), FrameLayout.LayoutParams(-1, -1))
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(48), dp(16), dp(28)) }
        frame.addView(ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(root) }, FrameLayout.LayoutParams(-1, -1))

        root.addView(TextView(this).apply { text = "Uygulama köprüsü"; textSize = 20f; setTextColor(Ui.INK); paint.isFakeBoldText = true })
        root.addView(TextView(this).apply {
            text = "Bilgisayarla Phoneix üzerinden konuşabilen uygulamalar."; setTextColor(Ui.DIM); setPadding(0, dp(4), 0, dp(12))
        })

        val allowedCard = Ui.card(this)
        allowedCard.addView(sectionTitle("İzinli uygulamalar", Ui.A1))
        allowedBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        allowedCard.addView(allowedBox, LinearLayout.LayoutParams(-1, -2))
        root.addView(allowedCard, LinearLayout.LayoutParams(-1, -2))

        deniedCard = Ui.card(this)
        deniedCard.addView(sectionTitle("Reddedilenler", Ui.DIM))
        deniedBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        deniedCard.addView(deniedBox, LinearLayout.LayoutParams(-1, -2))
        root.addView(deniedCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })

        setContentView(frame); Ui.window(this)
        render()
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun sectionTitle(title: String, color: Int) = TextView(this).apply {
        text = title.uppercase(); textSize = 11f; setTextColor(color); paint.isFakeBoldText = true
        letterSpacing = 0.12f; setPadding(0, 0, 0, dp(8))
    }

    private fun appIcon(pkg: String): Drawable? = if (pkg.isEmpty()) null else try {
        packageManager.getApplicationIcon(pkg)
    } catch (_: Exception) { null }

    private fun render() {
        allowedBox.removeAllViews()
        val allowed = Bridge.allowedList(this).sortedBy { it.second.lowercase() }
        if (allowed.isEmpty()) {
            allowedBox.addView(TextView(this).apply {
                text = "İzinli uygulama yok."; textSize = 14f; setTextColor(Ui.DIM); setPadding(0, dp(4), 0, dp(4))
            })
        } else {
            allowed.forEachIndexed { idx, (app, rawName) ->
                val pkg = Bridge.record(this, app)?.pkg.orEmpty()
                val label = rawName.ifBlank { if (pkg.isNotEmpty()) Bridge.labelOf(this, pkg) else app }
                if (idx > 0) allowedBox.addView(divider())
                allowedBox.addView(itemRow(label, pkg.ifBlank { app }, appIcon(pkg), "Kaldır", Ui.BAD) {
                    val target = if (pkg.isNotEmpty()) "$label ($pkg)" else label
                    AlertDialog.Builder(this)
                        .setTitle("İzni kaldır")
                        .setMessage("$target artık bilgisayarla konuşamayacak.")
                        .setPositiveButton("Kaldır") { _, _ -> Bridge.revoke(this, app); render() }
                        .setNegativeButton("Vazgeç", null)
                        .show()
                })
            }
        }

        deniedBox.removeAllViews()
        val denied = Bridge.deniedList(this).sortedBy { it.second.lowercase() }
        deniedCard.visibility = if (denied.isEmpty()) View.GONE else View.VISIBLE
        denied.forEachIndexed { idx, (app, rawName) ->
            val pkg = Bridge.record(this, app)?.pkg.orEmpty()
            val label = rawName.ifBlank { if (pkg.isNotEmpty()) Bridge.labelOf(this, pkg) else app }
            if (idx > 0) deniedBox.addView(divider())
            deniedBox.addView(itemRow(label, pkg.ifBlank { app }, appIcon(pkg), "Tekrar sor", Ui.A1) {
                Bridge.forget(this, app)
                render()
            })
        }
    }

    private fun divider() = View(this).apply {
        setBackgroundColor(Ui.LINE)
        layoutParams = LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(4); bottomMargin = dp(4) }
    }

    private fun itemRow(label: String, sub: String, icon: Drawable?, actionText: String, actionColor: Int, onClick: () -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        if (icon != null) {
            row.addView(ImageView(this).apply { setImageDrawable(icon) }, LinearLayout.LayoutParams(dp(36), dp(36)).apply { rightMargin = dp(12) })
        }
        val tx = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        tx.addView(TextView(this).apply {
            text = label; textSize = 15f; setTextColor(Ui.INK); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        })
        tx.addView(TextView(this).apply {
            text = sub; textSize = 12f; setTextColor(Ui.DIM); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        })
        row.addView(tx, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(10) })
        row.addView(TextView(this).apply {
            text = actionText; textSize = 13f; setTextColor(actionColor); paint.isFakeBoldText = true
            gravity = Gravity.CENTER; isClickable = true
            background = Ui.round(this@BridgeAppsActivity, Ui.GLASS, 10, Ui.LINE)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { onClick() }
            Ui.pressable(this)
        })
        return row
    }
}
