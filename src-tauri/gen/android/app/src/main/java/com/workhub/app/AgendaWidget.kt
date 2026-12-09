// Copiado para gen/android pelo scripts/patch-android.mjs (a linha "package" é trocada).
// Widget de agenda: lê o calendário publicado do Outlook (.ics) e mostra os próximos compromissos.
package com.workhub.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.DateFormat
import android.view.View
import android.widget.RemoteViews
import androidx.core.widget.RemoteViewsCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Link do calendário, compromissos já lidos e o estado da última sincronização. */
object AgendaStore {
  private const val PREFS = "workhub_agenda"
  private const val EVENTS_FILE = "agenda_events.json"

  private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

  fun url(ctx: Context): String? = prefs(ctx).getString("url", null)
  fun setUrl(ctx: Context, url: String) = prefs(ctx).edit().putString("url", url).apply()

  fun lastSync(ctx: Context): Long = prefs(ctx).getLong("last_sync", 0)
  fun lastError(ctx: Context): String? = prefs(ctx).getString("last_error", null)
  /** "Atualizando…" some sozinho depois de 2 min, caso a tarefa tenha sido interrompida. */
  fun syncing(ctx: Context): Boolean =
    System.currentTimeMillis() - prefs(ctx).getLong("syncing_since", 0) < 120_000
  fun setSyncing(ctx: Context, on: Boolean) =
    prefs(ctx).edit().putLong("syncing_since", if (on) System.currentTimeMillis() else 0).apply()

  fun saveEvents(ctx: Context, events: List<AgendaEvent>) {
    val arr = JSONArray()
    for (e in events) {
      arr.put(JSONObject().put("t", e.title).put("l", e.location).put("s", e.start).put("e", e.end).put("a", e.allDay))
    }
    val tmp = File(ctx.filesDir, "$EVENTS_FILE.tmp")
    tmp.writeText(arr.toString())
    tmp.renameTo(File(ctx.filesDir, EVENTS_FILE))
    prefs(ctx).edit().putLong("last_sync", System.currentTimeMillis()).remove("last_error").apply()
  }

  fun loadEvents(ctx: Context): List<AgendaEvent> = try {
    val arr = JSONArray(File(ctx.filesDir, EVENTS_FILE).readText())
    (0 until arr.length()).map {
      val o = arr.getJSONObject(it)
      AgendaEvent(o.getString("t"), o.optString("l"), o.getLong("s"), o.getLong("e"), o.optBoolean("a"))
    }
  } catch (e: Exception) { emptyList() }

  fun setError(ctx: Context, msg: String) = prefs(ctx).edit().putString("last_error", msg).apply()
}

object AgendaSync {
  private const val PERIODIC = "workhub-agenda-periodic"
  private const val NOW = "workhub-agenda-now"
  private const val DAYS_AHEAD = 14L
  private const val MAX_BYTES = 15 * 1024 * 1024

  /** Aceita https://, http:// e webcal(s)://. Devolve null se não for um link. */
  fun normalizeUrl(raw: String): String? {
    val s = raw.trim()
    val fixed = when {
      s.startsWith("webcals://", true) -> "https://" + s.substring(10)
      s.startsWith("webcal://", true) -> "https://" + s.substring(9)
      else -> s
    }
    val uri = Uri.parse(fixed)
    if (uri.scheme?.lowercase() !in setOf("https", "http") || uri.host.isNullOrEmpty()) return null
    return fixed
  }

  private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

  fun schedulePeriodic(ctx: Context) {
    val req = PeriodicWorkRequestBuilder<AgendaRefreshWorker>(30, TimeUnit.MINUTES)
      .setConstraints(network).build()
    WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, req)
  }

  fun refreshNow(ctx: Context) {
    AgendaStore.setSyncing(ctx, true)
    AgendaWidgetProvider.updateAll(ctx)
    // Sem exigir rede: offline, falha na hora e o widget mostra o erro em vez de ficar esperando.
    val req = OneTimeWorkRequestBuilder<AgendaRefreshWorker>().build()
    WorkManager.getInstance(ctx).enqueueUniqueWork(NOW, ExistingWorkPolicy.REPLACE, req)
  }

  fun cancel(ctx: Context) {
    WorkManager.getInstance(ctx).cancelUniqueWork(PERIODIC)
    WorkManager.getInstance(ctx).cancelUniqueWork(NOW)
  }

  /** Baixa e lê o calendário. Lança exceção com mensagem amigável se algo falhar. */
  fun fetch(url: String): List<AgendaEvent> {
    val ics = try {
      download(url)
    } catch (e: java.net.UnknownHostException) {
      throw Exception("Sem conexão com a internet")
    } catch (e: java.net.SocketTimeoutException) {
      throw Exception("O servidor demorou demais para responder")
    } catch (e: javax.net.ssl.SSLException) {
      throw Exception("Falha na conexão segura")
    }
    if (!ics.contains("BEGIN:VCALENDAR")) throw Exception("O link não devolveu um calendário (.ics)")
    val now = Instant.now()
    val from = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant()
    return IcsParser.parse(ics, minOf(from, now), now.plusSeconds(DAYS_AHEAD * 86_400))
  }

  fun sync(ctx: Context) {
    val url = AgendaStore.url(ctx) ?: return
    AgendaStore.saveEvents(ctx, fetch(url))
  }

  private fun download(url: String): String {
    var current = URL(url)
    repeat(5) {
      val conn = current.openConnection() as HttpURLConnection
      try {
        conn.connectTimeout = 20_000
        conn.readTimeout = 30_000
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("Accept", "text/calendar, */*")
        val code = conn.responseCode
        if (code in 300..399) {
          val loc = conn.getHeaderField("Location") ?: throw Exception("Redirecionamento inválido")
          current = URL(current, loc)
          return@repeat
        }
        if (code == 404 || code == 410) throw Exception("Calendário não encontrado (o link pode ter sido desativado)")
        if (code !in 200..299) throw Exception("O servidor respondeu $code")
        val bytes = conn.inputStream.use { input ->
          val buf = java.io.ByteArrayOutputStream()
          val chunk = ByteArray(64 * 1024)
          while (true) {
            val n = input.read(chunk)
            if (n < 0) break
            buf.write(chunk, 0, n)
            if (buf.size() > MAX_BYTES) throw Exception("Calendário grande demais")
          }
          buf.toByteArray()
        }
        return String(bytes, Charsets.UTF_8)
      } finally {
        conn.disconnect()
      }
    }
    throw Exception("Redirecionamentos demais")
  }
}

class AgendaRefreshWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
  override fun doWork(): Result {
    val ctx = applicationContext
    return try {
      AgendaSync.sync(ctx)
      Result.success()
    } catch (e: Exception) {
      AgendaStore.setError(ctx, e.message ?: "Falha ao atualizar")
      Result.success()
    } finally {
      AgendaStore.setSyncing(ctx, false)
      AgendaWidgetProvider.updateAll(ctx)
    }
  }
}

class AgendaWidgetProvider : AppWidgetProvider() {

  override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
    for (id in ids) render(ctx, mgr, id)
    if (AgendaStore.url(ctx) != null) AgendaSync.schedulePeriodic(ctx)
  }

  override fun onEnabled(ctx: Context) {
    if (AgendaStore.url(ctx) != null) {
      AgendaSync.schedulePeriodic(ctx)
      AgendaSync.refreshNow(ctx)
    }
  }

  override fun onDisabled(ctx: Context) {
    AgendaSync.cancel(ctx)
    AgendaStore.setSyncing(ctx, false)
  }

  override fun onReceive(ctx: Context, intent: Intent) {
    if (intent.action == ACTION_REFRESH) {
      if (AgendaStore.url(ctx) != null) AgendaSync.refreshNow(ctx)
      return
    }
    super.onReceive(ctx, intent)
  }

  companion object {
    const val ACTION_REFRESH = "com.workhub.app.AGENDA_REFRESH"
    const val ACTION_OPEN_CALENDAR = "com.workhub.app.OPEN_CALENDAR"
    const val EXTRA_DATE = "date"

    /** Página da agenda do Outlook web; com [date] (aaaa-mm-dd), abre na visão daquele dia. */
    fun calendarUrl(date: String?): String {
      val d = date?.let { try { LocalDate.parse(it) } catch (e: Exception) { null } }
        ?: return "https://outlook.cloud.microsoft/calendar/"
      return "https://outlook.cloud.microsoft/calendar/view/day/${d.year}/${d.monthValue}/${d.dayOfMonth}"
    }

    fun updateAll(ctx: Context) {
      val mgr = AppWidgetManager.getInstance(ctx)
      for (id in mgr.getAppWidgetIds(ComponentName(ctx, AgendaWidgetProvider::class.java))) render(ctx, mgr, id)
    }

    fun render(ctx: Context, mgr: AppWidgetManager, widgetId: Int) {
      val views = RemoteViews(ctx.packageName, R.layout.agenda_widget)
      val configured = AgendaStore.url(ctx) != null

      views.setTextViewText(R.id.agenda_status, statusText(ctx, configured))
      views.setOnClickPendingIntent(R.id.agenda_header, openCalendar(ctx, null, 0))
      views.setOnClickPendingIntent(R.id.agenda_refresh, PendingIntent.getBroadcast(
        ctx, 0, Intent(ctx, AgendaWidgetProvider::class.java).setAction(ACTION_REFRESH),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
      views.setOnClickPendingIntent(R.id.agenda_settings, PendingIntent.getActivity(
        ctx, widgetId,
        Intent(ctx, AgendaConfigActivity::class.java)
          .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
          .setData(Uri.parse("workhub-agenda://config/$widgetId")),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
      views.setViewVisibility(R.id.agenda_refresh, if (configured) View.VISIBLE else View.GONE)

      views.setEmptyView(R.id.agenda_list, R.id.agenda_empty)
      views.setTextViewText(R.id.agenda_empty, ctx.getString(
        if (configured) R.string.agenda_widget_empty else R.string.agenda_widget_not_configured))
      // O modelo é mutável para receber a data de cada item (fill-in).
      views.setPendingIntentTemplate(R.id.agenda_list, PendingIntent.getActivity(
        ctx, 1, Intent(ctx, MainActivity::class.java).setAction(ACTION_OPEN_CALENDAR),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE))

      val items = if (configured) buildItems(ctx) else RemoteViewsCompat.RemoteCollectionItems.Builder()
        .setViewTypeCount(2).build()
      RemoteViewsCompat.setRemoteAdapter(ctx, views, widgetId, R.id.agenda_list, items)
      mgr.updateAppWidget(widgetId, views)
    }

    private fun openCalendar(ctx: Context, date: String?, req: Int): PendingIntent =
      PendingIntent.getActivity(
        ctx, 100 + req,
        Intent(ctx, MainActivity::class.java).setAction(ACTION_OPEN_CALENDAR).putExtra(EXTRA_DATE, date),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun statusText(ctx: Context, configured: Boolean): String {
      if (!configured) return ctx.getString(R.string.agenda_widget_tap_settings)
      if (AgendaStore.syncing(ctx)) return ctx.getString(R.string.agenda_widget_syncing)
      val last = AgendaStore.lastSync(ctx)
      val error = AgendaStore.lastError(ctx)
      val time = if (last > 0) DateFormat.getTimeFormat(ctx).format(java.util.Date(last)) else null
      return when {
        error != null && time != null -> ctx.getString(R.string.agenda_widget_error_since, time)
        error != null -> error
        time != null -> ctx.getString(R.string.agenda_widget_updated_at, time)
        else -> ctx.getString(R.string.agenda_widget_syncing)
      }
    }

    private fun buildItems(ctx: Context): RemoteViewsCompat.RemoteCollectionItems {
      val zone = ZoneId.systemDefault()
      val now = System.currentTimeMillis()
      val today = LocalDate.now(zone)
      val locale = Locale.getDefault()
      val dayFmt = DateTimeFormatter.ofPattern("EEE, d 'de' MMM", locale)
      val timeFmt = DateTimeFormatter.ofPattern(if (DateFormat.is24HourFormat(ctx)) "HH:mm" else "h:mm a", locale)

      val upcoming = AgendaStore.loadEvents(ctx).filter { it.end > now || (it.end == it.start && it.start >= now - 60_000) }
      val builder = RemoteViewsCompat.RemoteCollectionItems.Builder().setHasStableIds(true).setViewTypeCount(2)
      val usedIds = HashSet<Long>()
      fun uniqueId(base: Long): Long { var id = base; while (!usedIds.add(id)) id++; return id }
      var lastDay: LocalDate? = null
      var count = 0
      for (e in upcoming) {
        if (count >= 60) break
        val startDay = Instant.ofEpochMilli(e.start).atZone(zone).toLocalDate()
        // Um compromisso que já começou (ou de vários dias) aparece em "Hoje".
        val day = if (startDay.isBefore(today)) today else startDay
        if (day != lastDay) {
          lastDay = day
          val label = when (day) {
            today -> ctx.getString(R.string.agenda_widget_today) + " · " + dayFmt.format(day)
            today.plusDays(1) -> ctx.getString(R.string.agenda_widget_tomorrow) + " · " + dayFmt.format(day)
            else -> dayFmt.format(day).replaceFirstChar { it.titlecase(locale) }
          }
          val header = RemoteViews(ctx.packageName, R.layout.agenda_widget_day)
          header.setTextViewText(R.id.agenda_day, label)
          builder.addItem(uniqueId(-day.toEpochDay() - 1_000_000), header)
        }

        val row = RemoteViews(ctx.packageName, R.layout.agenda_widget_item)
        val s = Instant.ofEpochMilli(e.start).atZone(zone)
        val en = Instant.ofEpochMilli(e.end).atZone(zone)
        val timeText = when {
          e.allDay -> ctx.getString(R.string.agenda_widget_all_day)
          e.start <= now && e.end > now -> ctx.getString(R.string.agenda_widget_now_until, timeFmt.format(en))
          e.end > e.start -> timeFmt.format(s) + " – " + timeFmt.format(en)
          else -> timeFmt.format(s)
        }
        row.setTextViewText(R.id.agenda_time, timeText)
        row.setTextViewText(R.id.agenda_title_text, e.title)
        row.setTextViewText(R.id.agenda_location, e.location)
        row.setViewVisibility(R.id.agenda_location, if (e.location.isEmpty()) View.GONE else View.VISIBLE)
        row.setOnClickFillInIntent(R.id.agenda_item, Intent().putExtra(EXTRA_DATE, day.toString()))
        builder.addItem(uniqueId((e.start / 1000) * 31 + e.title.hashCode().toLong()), row)
        count++
      }
      return builder.build()
    }
  }
}
