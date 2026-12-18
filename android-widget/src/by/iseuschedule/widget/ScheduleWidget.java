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
import android.view.Gravity;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RemoteViews;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.AdapterView;
import android.view.View;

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
                place = parts[i].replaceFirst("^ауд\\.", "Ауд.").replaceAll(",\\s*[КK]\\s*(\\d+)", " · К$1");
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
        view.setTextViewText(R.id.current_title, current == null ?
                (knownToday ? "Сейчас пар нет" : "Сейчас · нет данных") : "Сейчас · " + current.title);
        boolean loading = context.getSystemService(JobScheduler.class).getPendingJob(JOB) != null;
        view.setTextViewText(R.id.current_meta, current == null ?
                (!knownToday && loading ? "Загрузка расписания…" : "") : caption(current, today));
        view.setTextViewText(R.id.next_title, next == null ? "Следующая · нет данных" : "Следующая · " + next.title);
        view.setTextViewText(R.id.next_meta, next == null ? "" : caption(next, today));
        Intent open = new Intent(context, Settings.class);
        view.setOnClickPendingIntent(R.id.widget_root, PendingIntent.getActivity(context, 0, open, FLAG));
        manager.updateAppWidget(widgets, view);

        Instant changeAt = today.plusDays(1).atStartOfDay(MINSK).toInstant();
        for (Lesson lesson : lessons) {
            if (lesson.start.isAfter(now) && lesson.start.isBefore(changeAt)) changeAt = lesson.start;
            if (lesson.end.isBefore(changeAt)) changeAt = lesson.end;
        }
        context.getSystemService(AlarmManager.class).set(
                AlarmManager.RTC, changeAt.toEpochMilli(), boundary(context));
    }

    private static String caption(Lesson lesson, LocalDate today) {
        return (lesson.day.equals(today) ? "" : DATE.format(lesson.day) + " · ")
                + lesson.time + (lesson.place.isEmpty() ? "" : " · " + lesson.place);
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
        @Override public void onCreate(Bundle saved) {
            super.onCreate(saved);
            SharedPreferences prefs = settings(this);
            LinearLayout panel = new LinearLayout(this);
            panel.setOrientation(LinearLayout.VERTICAL);
            panel.setGravity(Gravity.CENTER_HORIZONTAL);
            int pad = Math.round(getResources().getDisplayMetrics().density * 24);
            panel.setPadding(pad, pad * 2, pad, pad);

            TextView title = new TextView(this);
            title.setText("Пары А61МФ1");
            title.setTextSize(24);
            panel.addView(title);
            addSpinner(panel, prefs, "Подгруппа", "lab", new String[]{"Все", "1-я", "2-я"});
            addSpinner(panel, prefs, "Английский", "english", new String[]{"Все", "Тюрдеева", "Никитина"});

            Button pin = new Button(this);
            pin.setText("Добавить виджет");
            pin.setOnClickListener(v -> {
                AppWidgetManager manager = AppWidgetManager.getInstance(this);
                if (!manager.isRequestPinAppWidgetSupported() ||
                        !manager.requestPinAppWidget(component(this), null, null)) {
                    Toast.makeText(this, "Выбери «Пары А61МФ1» в меню виджетов Samsung.", Toast.LENGTH_LONG).show();
                }
            });
            panel.addView(pin);
            Button refresh = new Button(this);
            refresh.setText("Обновить расписание");
            refresh.setOnClickListener(v -> {
                queueRefresh(this);
                Toast.makeText(this, "Запрашиваю расписание", Toast.LENGTH_SHORT).show();
            });
            panel.addView(refresh);
            if (AppWidgetManager.getInstance(this).getAppWidgetIds(component(this)).length > 0) {
                LocalDate week = monday(LocalDate.now(MINSK));
                if (!prefs.contains("week:" + week)) queueRefresh(this);
            }
            Button web = new Button(this);
            web.setText("Открыть расписание");
            web.setOnClickListener(v -> startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(SITE))));
            panel.addView(web);
            setContentView(panel);
        }

        private void addSpinner(LinearLayout panel, SharedPreferences prefs, String text, String key, String[] options) {
            TextView label = new TextView(this);
            label.setText(text);
            panel.addView(label);
            Spinner spinner = new Spinner(this);
            spinner.setId(View.generateViewId());
            label.setLabelFor(spinner.getId());
            ArrayAdapter<String> choices = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, options);
            choices.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            spinner.setAdapter(choices);
            spinner.setSelection(prefs.getInt(key, 0));
            spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                    prefs.edit().putInt(key, position).apply();
                    render(Settings.this);
                }

                @Override public void onNothingSelected(AdapterView<?> parent) {}
            });
            panel.addView(spinner);
        }
    }
}
