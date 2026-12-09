// Copiado para gen/android pelo scripts/patch-android.mjs (a linha "package" é trocada).
// Tela aberta ao adicionar o widget (ou pela engrenagem dele): pede o link do calendário publicado.
package com.workhub.app

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.util.concurrent.Executors

class AgendaConfigActivity : AppCompatActivity() {

  private var widgetId = AppWidgetManager.INVALID_APPWIDGET_ID

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    widgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
    // Se o usuário voltar sem salvar, o launcher descarta o widget recém-adicionado.
    setResult(Activity.RESULT_CANCELED, resultIntent())

    setContentView(R.layout.agenda_config)
    val root = findViewById<View>(R.id.agenda_config_root)
    ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
      val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
      v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
      WindowInsetsCompat.CONSUMED
    }

    val input = findViewById<EditText>(R.id.agenda_config_url)
    val status = findViewById<TextView>(R.id.agenda_config_status)
    val progress = findViewById<ProgressBar>(R.id.agenda_config_progress)
    val save = findViewById<Button>(R.id.agenda_config_save)
    val cancel = findViewById<Button>(R.id.agenda_config_cancel)

    if (savedInstanceState == null) AgendaStore.url(this)?.let { input.setText(it) }
    cancel.setOnClickListener { finish() }

    save.setOnClickListener {
      val url = AgendaSync.normalizeUrl(input.text.toString())
      if (url == null) {
        status.text = getString(R.string.agenda_config_invalid)
        status.visibility = View.VISIBLE
        return@setOnClickListener
      }
      save.isEnabled = false
      progress.visibility = View.VISIBLE
      status.text = getString(R.string.agenda_config_testing)
      status.visibility = View.VISIBLE
      // Testa o link antes de salvar: assim um link errado aparece aqui, não no widget.
      Executors.newSingleThreadExecutor().execute {
        val result = runCatching { AgendaSync.fetch(url) }
        runOnUiThread {
          if (isFinishing || isDestroyed) return@runOnUiThread
          progress.visibility = View.GONE
          save.isEnabled = true
          result.onSuccess { events ->
            AgendaStore.setUrl(this, url)
            AgendaStore.saveEvents(this, events)
            AgendaSync.schedulePeriodic(this)
            AgendaWidgetProvider.updateAll(this)
            setResult(Activity.RESULT_OK, resultIntent())
            finish()
          }.onFailure { e ->
            status.text = getString(R.string.agenda_config_failed, e.message ?: e.javaClass.simpleName)
          }
        }
      }
    }
  }

  private fun resultIntent() = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
}
