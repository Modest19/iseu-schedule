package by.iseuschedule.widget;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.content.res.ColorStateList;
import android.graphics.Paint;
import android.content.res.Configuration;
import android.content.ActivityNotFoundException;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.window.OnBackInvokedDispatcher;
import android.widget.RemoteViews;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ScheduleWidget extends AppWidgetProvider {
    private static final String SITE = "https://iseu-schedule.onrender.com";
    private static final String BOUNDARY = "by.iseuschedule.widget.BOUNDARY";
    private static final int JOB = 6101;
    private static final String[] PALETTE_KEYS = {"card", "ink", "line", "next", "accent"};
    private static final int[] PALETTE_LIGHT = {0xFFFFFFFF, 0xFF16362C, 0xFFD4DFD5, 0xFFE4F2DC};
    private static final int[] PALETTE_DARK = {0xFF1C2A22, 0xFFE6EEE6, 0xFF34493A, 0xFF25432C};
    private static final ZoneId MINSK = ZoneId.of("Europe/Minsk");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("d MMM", new Locale("ru"));
    private static final Pattern TIME = Pattern.compile("^(\\d{1,2}):(\\d{2})\\s*[-–—]\\s*(\\d{1,2}):(\\d{2})");
    private static final Pattern LAB = Pattern.compile("(?iu)(?:^|[^0-9])([12])\\s*п\\s*/\\s*гр");
    private static final Locale RU = new Locale("ru");
    private static final int FLAG = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;

    @Override public void onUpdate(Context context, AppWidgetManager manager, int[] ids) {
        queueRefresh(context);
    }

    @Override public void onReceive(Context context, Intent intent) {
        super.onReceive(context, intent);
        if (BOUNDARY.equals(intent.getAction())) render(context);
    }

    @Override public void onDisabled(Context context) {
        context.getSystemService(AlarmManager.class).cancel(boundary(context));
        context.getSystemService(JobScheduler.class).cancel(JOB);
    }

    private static SharedPreferences settings(Context context) {
        return context.getSharedPreferences("schedule-widget", Context.MODE_PRIVATE);
    }

    private static ComponentName component(Context context) {
        return new ComponentName(context, ScheduleWidget.class);
    }

    private static PendingIntent boundary(Context context) {
        return PendingIntent.getBroadcast(context, 0,
                new Intent(context, ScheduleWidget.class).setAction(BOUNDARY), FLAG);
    }

    private static LocalDate monday(LocalDate day) {
        return day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
    }

    private static void queueRefresh(Context context) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler.getPendingJob(JOB) == null) {
            JobInfo.Builder job = new JobInfo.Builder(JOB, new ComponentName(context, Refresh.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY);
            if (Build.VERSION.SDK_INT < 31 ||
                    scheduler.schedule(job.setExpedited(true).build()) != JobScheduler.RESULT_SUCCESS) {
                if (Build.VERSION.SDK_INT >= 31) job.setExpedited(false);
                scheduler.schedule(job.build());
            }
        }
        render(context);
    }

    private static final class Lesson {
        final LocalDate day;
        final Instant start, end;
        final String title, time, place;

        Lesson(LocalDate day, Matcher clock, String subject, String place) {
            this.day = day;
            start = instantAt(day, clock.group(1), clock.group(2));
            end = instantAt(day, clock.group(3), clock.group(4));
            title = subject;
            time = clock.group(1) + ":" + clock.group(2) + "–" + clock.group(3) + ":" + clock.group(4);
            this.place = place;
        }
    }

    private static Instant instantAt(LocalDate day, String hour, String minute) {
        return day.atTime(Integer.parseInt(hour), Integer.parseInt(minute)).atZone(MINSK).toInstant();
    }

    private static boolean allowed(String row, String subject, String[] parts, int lab, int english) {
        if (subject.contains("иностранный язык") || subject.contains("английский язык")) {
            if (english == 0) return true;
            String teacherDetails = String.join(" · ", java.util.Arrays.copyOfRange(parts, 2, parts.length))
                    .toLowerCase(RU).replace('ё', 'е');
            if (parts.length <= 2 || !teacherDetails.matches(".*[а-я]+\\s+[а-я]+\\s+[а-я]+.*")) return true;
            return (english == 1) == teacherDetails.contains("тюрдеева");
        }
        if (lab == 0) return true;
        Matcher groups = LAB.matcher(row);
        boolean hasGroup = false;
        while (groups.find()) {
            hasGroup = true;
            if (Integer.toString(lab).equals(groups.group(1))) return true;
        }
        return !hasGroup;
    }

    private static Lesson parse(LocalDate day, String row, int lab, int english) {
        String[] parts = row.split(" · ");
        if (parts.length < 2 || !allowed(row, parts[1].toLowerCase(RU), parts, lab, english)) return null;
        Matcher time = TIME.matcher(parts[0]);
        if (!time.find()) return null;
        String place = "";
        for (int i = 2; i < parts.length; i++) {
            if (parts[i].toLowerCase(RU).startsWith("ауд.")) {
                place = parts[i].replaceFirst("^ауд\\.", "Ауд.").replaceAll(",\\s*[КK]\\s*(\\d+)", " · Корпус $1");
                break;
            }
        }
        try {
            Lesson lesson = new Lesson(day, time, parts[1], place);
            return lesson.end.isAfter(lesson.start) ? lesson : null;
        } catch (java.time.DateTimeException ignored) {
            return null;
        }
    }

    private static Bitmap surface(int width, int height, int radius, int fill, int border) {
        Bitmap image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(image);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(fill);
        canvas.drawRoundRect(0, 0, width, height, radius, radius, paint);
        paint.setColor(border);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.5f);
        canvas.drawRoundRect(1, 1, width - 1, height - 1, radius, radius, paint);
        return image;
    }

    private static void themeWidget(Context context, SharedPreferences prefs, RemoteViews view) {
        boolean night = (context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        int[] defaults = night ? PALETTE_DARK : PALETTE_LIGHT;
        int card = prefs.getInt("palette:card", defaults[0]);
        int ink = prefs.getInt("palette:ink", defaults[1]);
        int line = prefs.getInt("palette:line", defaults[2]);
        int next = prefs.getInt("palette:next", defaults[3]);
        int accent = prefs.getInt("palette:accent", night ? 0xFF689852 : 0xFF39734B);
        view.setImageViewBitmap(R.id.current_surface, surface(360, 76, 15, card, line));
        view.setImageViewBitmap(R.id.next_surface, surface(360, 76, 15, next, accent));
        if (Build.VERSION.SDK_INT >= 31) {
            ColorStateList outline = ColorStateList.valueOf(accent);
            for (int id : new int[]{R.id.current_room, R.id.next_room,
                    R.id.current_countdown, R.id.next_countdown, R.id.current_hint, R.id.next_hint}) {
                view.setColorStateList(id, "setBackgroundTintList", outline);
            }
        }
        for (int id : new int[]{R.id.current_label, R.id.current_title, R.id.current_meta,
                R.id.next_label, R.id.next_title, R.id.next_meta, R.id.current_countdown,
                R.id.next_countdown, R.id.current_hint, R.id.next_hint, R.id.current_room, R.id.next_room}) {
            view.setTextColor(id, ink);
        }
    }

    private static void lessonFacts(RemoteViews view, Lesson lesson, LocalDate today, Instant now, boolean current) {
        int time = current ? R.id.current_meta : R.id.next_meta;
        int room = current ? R.id.current_room : R.id.next_room;
        int timer = current ? R.id.current_countdown : R.id.next_countdown;
        int hint = current ? R.id.current_hint : R.id.next_hint;
        boolean hasRoom = lesson != null && !lesson.place.isEmpty();
        boolean sameDay = lesson != null && lesson.day.equals(today);
        view.setTextViewText(time, lesson == null ? "" : lesson.time);
        view.setTextViewText(room, hasRoom ? lesson.place : "");
        view.setViewVisibility(room, hasRoom ? View.VISIBLE : View.GONE);
        view.setViewVisibility(timer, sameDay ? View.VISIBLE : View.GONE);
        view.setViewVisibility(hint, lesson != null && !sameDay ? View.VISIBLE : View.GONE);
        view.setTextViewText(hint, lesson == null ? "" : lesson.day.equals(today.plusDays(1))
                ? "Завтра" : DATE.format(lesson.day));
        view.setChronometerCountDown(timer, true);
        long remaining = lesson == null ? 0 : (current ? lesson.end : lesson.start).toEpochMilli() - now.toEpochMilli();
        view.setChronometer(timer, SystemClock.elapsedRealtime() + Math.max(0, remaining),
                current ? "Ещё %s" : "Через %s", sameDay);
    }

    private static void render(Context context) {
        AppWidgetManager manager = AppWidgetManager.getInstance(context);
        int[] widgets = manager.getAppWidgetIds(component(context));
        if (widgets.length == 0) return;
        SharedPreferences prefs = settings(context);
        Instant now = Instant.now();
        LocalDate today = now.atZone(MINSK).toLocalDate();
        int lab = prefs.getInt("lab", 0), english = prefs.getInt("english", 0);
        List<Lesson> lessons = new ArrayList<>();
        boolean knownToday = false;
        for (int i = 0; i <= 1; i++) {
            String cache = prefs.getString("week:" + monday(today).plusWeeks(i), "");
            if (cache.isEmpty()) continue;
            try {
                JSONObject week = new JSONObject(cache);
                knownToday |= week.has(today.toString());
                for (java.util.Iterator<String> dates = week.keys(); dates.hasNext();) {
                    String dayKey = dates.next();
                    LocalDate day = LocalDate.parse(dayKey);
                    if (day.isBefore(today)) continue;
                    JSONArray rows = week.optJSONArray(dayKey);
                    if (rows == null) continue;
                    for (int n = 0; n < rows.length(); n++) {
                        Lesson lesson = parse(day, rows.optString(n), lab, english);
                        if (lesson != null && lesson.end.isAfter(now)) lessons.add(lesson);
                    }
                }
            } catch (Exception ignored) {
                // A failed refresh or damaged cache must not break the launcher.
            }
        }
        lessons.sort(Comparator.comparing(lesson -> lesson.start));
        Lesson current = null, next = null;
        for (Lesson lesson : lessons) {
            if (lesson.start.isAfter(now)) {
                next = lesson;
                break;
            }
            if (current == null) current = lesson;
        }
        RemoteViews view = new RemoteViews(context.getPackageName(), R.layout.schedule_widget);
        themeWidget(context, prefs, view);
        view.setTextViewText(R.id.current_title, current == null ?
                (knownToday ? "Пар нет" : "Нет данных") : current.title);
        view.setTextViewText(R.id.next_title, next == null ? "Нет данных" : next.title);
        lessonFacts(view, current, today, now, true);
        lessonFacts(view, next, today, now, false);
        if (!knownToday && current == null && context.getSystemService(JobScheduler.class).getPendingJob(JOB) != null) {
            view.setTextViewText(R.id.current_title, "Загрузка расписания…");
        }
        Intent open = new Intent(context, Settings.class);
        view.setOnClickPendingIntent(R.id.widget_root, PendingIntent.getActivity(context, 0, open, FLAG));
        manager.updateAppWidget(widgets, view);

        Instant changeAt = today.plusDays(1).atStartOfDay(MINSK).toInstant();
        for (Lesson lesson : lessons) {
            if (lesson.start.isAfter(now) && lesson.start.isBefore(changeAt)) changeAt = lesson.start;
            if (lesson.end.isBefore(changeAt)) changeAt = lesson.end;
        }
        AlarmManager alarms = context.getSystemService(AlarmManager.class);
        long when = changeAt.toEpochMilli();
        PendingIntent update = boundary(context);
        if (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) {
            try {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC, when, update);
                return;
            } catch (SecurityException ignored) {
                // Android can revoke exact-alarm access between the check and scheduling.
            }
        }
        alarms.setAndAllowWhileIdle(AlarmManager.RTC, when, update);
    }

    private static String fetch(LocalDate monday) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(SITE + "/api/week?date=" + monday).openConnection();
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(50000);
        try {
            if (conn.getResponseCode() != 200) return null;
            try (InputStream input = conn.getInputStream(); ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                byte[] chunk = new byte[4096];
                for (int n; (n = input.read(chunk)) != -1;) {
                    if (bytes.size() + n > 262144) return null;
                    bytes.write(chunk, 0, n);
                }
                String data = new String(bytes.toByteArray(), StandardCharsets.UTF_8);
                JSONObject week = new JSONObject(data);
                for (int day = 0; day < 7; day++) {
                    if (week.optJSONArray(monday.plusDays(day).toString()) != null) return data;
                }
                return null;
            }
        } finally {
            conn.disconnect();
        }
    }

    public static final class Refresh extends JobService {
        private final ExecutorService worker = Executors.newSingleThreadExecutor();
        private Future<?> download;

        @Override public boolean onStartJob(JobParameters params) {
            download = worker.submit(() -> {
                SharedPreferences prefs = settings(this);
                LocalDate start = monday(LocalDate.now(MINSK));
                for (int i = 0; i <= 1 && !Thread.currentThread().isInterrupted(); i++) {
                    LocalDate date = start.plusWeeks(i);
                    try {
                        String data = fetch(date);
                        if (data != null) prefs.edit().putString("week:" + date, data).apply();
                    } catch (Exception ignored) {
                        // Keep the last successfully saved week.
                    }
                    render(this);
                }
                SharedPreferences.Editor cleanup = prefs.edit();
                for (String name : prefs.getAll().keySet()) {
                    if (name.startsWith("week:") && name.substring(5).compareTo(start.toString()) < 0) {
                        cleanup.remove(name);
                    }
                }
                cleanup.apply();
                jobFinished(params, false);
                render(this);
            });
            return true;
        }

        @Override public boolean onStopJob(JobParameters params) {
            if (download != null) download.cancel(true);
            return true;
        }

        @Override public void onDestroy() {
            worker.shutdownNow();
            super.onDestroy();
        }
    }

    public static final class Settings extends Activity {
        private static final String SITE_HOST = "iseu-schedule.onrender.com";
        private static final String ADD_WIDGET = "/_android-widget/add";
        private static final String PRECISE_WIDGET = "/_android-widget/precise";
        private static final String READ_FILTERS =
                "(() => {" +
                "  const lab = document.querySelector('#subgroup button[aria-pressed=true]')?.dataset.group;" +
                "  const teacher = document.querySelector('#english-teacher')?.selectedOptions[0]?.dataset.homeworkAudience;" +
                "  const palette = getComputedStyle(document.documentElement);" +
                "  return [lab === '1' ? 1 : lab === '2' ? 2 : 0," +
                "          teacher === 'english-turdeeva' ? 1 : teacher === 'english-nikitina' ? 2 : 0," +
                "          ...['card','ink','line','next'].map(key => palette.getPropertyValue('--' + key).trim())," +
                "          (palette.getPropertyValue('--accent-border') || palette.getPropertyValue('--leaf')).trim()];" +
                "})()";
        private static final String ADD_BUTTON = (
                "(() => {" +
                "  const actions = document.querySelector('#schedule-settings .settings-actions');" +
                "  if (!actions || document.getElementById('android-add-widget')) return;" +
                "  const button = document.createElement('a');" +
                "  button.id = 'android-add-widget';" +
                "  button.href = '/_android-widget/add';" +
                "  button.textContent = 'Добавить виджет';" +
                "  button.style.cssText = 'display:inline-grid;place-items:center;min-height:44px;padding:8px 11px;margin-inline-end:auto;border:1px solid var(--line);border-radius:12px;color:inherit;text-decoration:none';" +
                "  button.addEventListener('click', () => {" +
                "    const [lab, english, card, ink, line, next, accent] = FILTERS;" +
                "    button.href = '/_android-widget/add?' + new URLSearchParams({lab, english, card, ink, line, next, accent});" +
                "  });" +
                "  actions.style.gap = '8px';" +
                "  actions.style.flexWrap = 'wrap';" +
                "  actions.prepend(button);" +
                "  if (PRECISE) {" +
                "    const precise = document.createElement('a');" +
                "    precise.id = 'android-precise-widget';" +
                "    precise.href = '/_android-widget/precise';" +
                "    precise.style.cssText = button.style.cssText;" +
                "    precise.textContent = 'Точное время виджета';" +
                "    actions.prepend(precise);" +
                "  }" +
                "})()").replace("FILTERS", READ_FILTERS.trim());
        private static final String BACK =
                "(() => {" +
                "  const dialog = document.activeElement?.closest('dialog[open]')" +
                "    || Array.from(document.querySelectorAll('dialog[open]')).pop();" +
                "  if (!dialog) return false;" +
                "  if (dialog.requestClose) dialog.requestClose(); else dialog.close();" +
                "  return true;" +
                "})()";
        private WebView website;

        @Override public void onCreate(Bundle saved) {
            super.onCreate(saved);
            FrameLayout panel = new FrameLayout(this);
            panel.setBackgroundColor(Color.rgb(25, 30, 27));
            panel.setOnApplyWindowInsetsListener((view, insets) -> {
                if (Build.VERSION.SDK_INT >= 30) {
                    android.graphics.Insets edges = insets.getInsets(
                            android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.ime());
                    panel.setPadding(edges.left, edges.top, edges.right, edges.bottom);
                }
                return insets;
            });
            if (Build.VERSION.SDK_INT < 30) panel.setFitsSystemWindows(true);
            website = new WebView(this);
            website.setBackgroundColor(Color.rgb(25, 30, 27));
            website.getSettings().setJavaScriptEnabled(true);
            website.getSettings().setDomStorageEnabled(true);
            website.getSettings().setAllowFileAccess(false);
            website.getSettings().setAllowContentAccess(false);
            website.getSettings().setMixedContentMode(android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW);
            website.setWebViewClient(new WebViewClient() {
                @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                    if (!request.isForMainFrame()) return false;
                    Uri url = request.getUrl();
                    if (isSchedulePage(url)) {
                        boolean precise = PRECISE_WIDGET.equals(url.getPath());
                        if (!precise && !ADD_WIDGET.equals(url.getPath())) return false;
                        if (isSchedulePage(Uri.parse(view.getUrl() == null ? "" : view.getUrl()))) {
                            if (precise) {
                                if (request.hasGesture() && Build.VERSION.SDK_INT >= 31) {
                                    Intent access = new Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                            Uri.parse("package:" + getPackageName()));
                                    try { startActivity(access); } catch (ActivityNotFoundException ignored) {}
                                }
                                return true;
                            }
                            String[] colors = new String[PALETTE_KEYS.length];
                            for (int i = 0; i < colors.length; i++) colors[i] = url.getQueryParameter(PALETTE_KEYS[i]);
                            savePreferences(filter(url, "lab"), filter(url, "english"), colors);
                            addWidget();
                        }
                        return true;
                    }
                    if (request.hasGesture() && "https".equals(url.getScheme())) {
                        try {
                            startActivity(new Intent(Intent.ACTION_VIEW, url));
                        } catch (ActivityNotFoundException ignored) {
                            Toast.makeText(Settings.this, "Ссылка не открылась.", Toast.LENGTH_SHORT).show();
                        }
                    }
                    return true;
                }

                @Override public void onPageFinished(WebView view, String url) {
                    if (isSchedulePage(Uri.parse(url))) {
                        AlarmManager alarms = getSystemService(AlarmManager.class);
                        boolean offer = Build.VERSION.SDK_INT >= 31 && !alarms.canScheduleExactAlarms();
                        view.evaluateJavascript(ADD_BUTTON.replace("PRECISE", Boolean.toString(offer)), null);
                        readPreferences();
                    }
                }
            });
            panel.addView(website, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            setContentView(panel);
            if (saved == null || website.restoreState(saved) == null) website.loadUrl(SITE + "/");
            if (Build.VERSION.SDK_INT >= 33) {
                getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                        OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::goBack);
            }
            AppWidgetManager manager = AppWidgetManager.getInstance(this);
            if (manager.getAppWidgetIds(component(this)).length > 0) queueRefresh(this);
        }

        private static boolean isSchedulePage(Uri url) {
            return "https".equals(url.getScheme()) && SITE_HOST.equals(url.getHost())
                    && (url.getPort() == -1 || url.getPort() == 443);
        }

        private static int filter(Uri url, String key) {
            String value = url.getQueryParameter(key);
            return "1".equals(value) ? 1 : "2".equals(value) ? 2 : 0;
        }

        private void savePreferences(int lab, int english, String[] colors) {
            SharedPreferences prefs = settings(this);
            SharedPreferences.Editor change = prefs.edit();
            boolean updated = prefs.getInt("lab", 0) != lab || prefs.getInt("english", 0) != english;
            change.putInt("lab", lab).putInt("english", english);
            for (int i = 0; i < PALETTE_KEYS.length; i++) {
                String value = colors[i];
                if (value == null || value.isEmpty()) continue;
                if (value.matches("#[0-9a-fA-F]{3}")) {
                    value = "#" + value.charAt(1) + value.charAt(1) + value.charAt(2)
                            + value.charAt(2) + value.charAt(3) + value.charAt(3);
                }
                try {
                    int color = Color.parseColor(value);
                    String key = "palette:" + PALETTE_KEYS[i];
                    if (!prefs.contains(key) || prefs.getInt(key, 0) != color) {
                        change.putInt(key, color);
                        updated = true;
                    }
                } catch (IllegalArgumentException ignored) {
                    // Unsupported custom colors keep their previous value.
                }
            }
            if (updated) {
                change.apply();
                render(this);
            }
        }

        private void addWidget() {
            AppWidgetManager manager = AppWidgetManager.getInstance(this);
            if (!manager.isRequestPinAppWidgetSupported() ||
                    !manager.requestPinAppWidget(component(this), null, null)) {
                Toast.makeText(this, "Выбери «Пары А61МФ1» в меню виджетов Samsung.", Toast.LENGTH_LONG).show();
            }
            queueRefresh(this);
        }

        private void goBack() {
            website.evaluateJavascript(BACK, result -> {
                if ("true".equals(result)) return;
                if (website.canGoBack()) website.goBack();
                else finish();
            });
        }

        @Override public void onBackPressed() {
            goBack();
        }

        private void readPreferences() {
            String url = website.getUrl();
            if (url == null || !isSchedulePage(Uri.parse(url))) return;
            website.evaluateJavascript(READ_FILTERS, result -> {
                try {
                    JSONArray values = new JSONArray(result);
                    String[] colors = new String[PALETTE_KEYS.length];
                    for (int i = 0; i < colors.length; i++) colors[i] = values.optString(i + 2, "");
                    savePreferences(values.getInt(0), values.getInt(1), colors);
                } catch (Exception ignored) {}
            });
        }

        @Override protected void onResume() {
            super.onResume();
            render(this);
        }

        @Override protected void onPause() {
            readPreferences();
            super.onPause();
        }

        @Override protected void onSaveInstanceState(Bundle outState) {
            website.saveState(outState);
            super.onSaveInstanceState(outState);
        }

        @Override protected void onDestroy() {
            ((android.view.ViewGroup) website.getParent()).removeView(website);
            website.destroy();
            super.onDestroy();
        }
    }
}
