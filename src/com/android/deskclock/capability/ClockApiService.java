/*
 * Copyright (C) 2026 The ArkUI Project; SPDX-License-Identifier: Apache-2.0
 *
 * Clock capability (alarms, timers, stopwatch) for ArkAssistant, exposed over
 * the same signature-protected Messenger bus as the notes capability
 * (permission APP_CAPABILITY; only the platform-signed ArkAssistant UID is
 * accepted). The service runs in the Clock app's main process, so it reuses
 * the in-process DataModel for timers and the stopwatch and the ClockProvider
 * content tables for alarms. Calls are reflected because the Clock app's
 * release classes are shrunk by R8. All methods execute on the main looper as
 * required by DataModel.
 */
package com.android.deskclock.capability;

import android.app.Service;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.Parcel;
import android.os.Process;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

public final class ClockApiService extends Service {
    private static final String TAG = "ArkAIClock";
    private static final String CALLER_PACKAGE = "org.arkui.assistant";
    private static final String PERMISSION = "org.arkui.assistant.permission.APP_CAPABILITY";
    private static final String CAPABILITY = "clock";
    private static final int MSG_CALL = 1;
    private static final int MSG_RESULT = 2;
    private static final int MSG_ERROR = 3;
    private static final int MAX_ARGS_CHARS = 8192;
    private static final int MAX_RESULT_CHARS = 16384;

    private static final String DATA_MODEL_CLASS = "com.android.deskclock.data.DataModel";
    private static final String TIMER_CLASS = "com.android.deskclock.data.Timer";
    private static final String STOPWATCH_CLASS = "com.android.deskclock.data.Stopwatch";
    private static final String LAP_CLASS = "com.android.deskclock.data.Lap";
    private static final String WEEKDAYS_CLASS = "com.android.deskclock.data.Weekdays";
    private static final String ALARM_CLASS = "com.android.deskclock.provider.Alarm";
    private static final String INSTANCE_CLASS = "com.android.deskclock.provider.AlarmInstance";
    private static final String STATE_MANAGER_CLASS = "com.android.deskclock.alarms.AlarmStateManager";
    private static final String TIMER_SERVICE_CLASS = "com.android.deskclock.timer.TimerService";
    private static final String ALARMS_URI = "content://com.android.deskclock/alarms";

    private Messenger messenger;

    /** Rejects any caller that is not ArkAssistant's own platform-signed UID. */
    private final Binder guardedBinder = new Binder() {
        @Override
        public boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            final int uid = Binder.getCallingUid();
            if (!trustedCaller(uid)) {
                Log.w(TAG, "rejected capability transaction from uid " + uid);
                return false;
            }
            try {
                return messenger.getBinder().transact(code, data, reply, flags);
            } catch (Exception error) {
                Log.w(TAG, "capability transaction failed: " + error.getClass().getSimpleName());
                return false;
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        // DataModel enforces the main looper for timers, stopwatch and alarm scheduling.
        messenger = new Messenger(new Handler(Looper.getMainLooper()) {
            @Override
            public void handleMessage(Message message) {
                ClockApiService.this.handle(message);
            }
        });
    }

    @Override
    public IBinder onBind(Intent intent) {
        return guardedBinder;
    }

    private boolean trustedCaller(int uid) {
        if (uid == Process.myUid() || uid <= 0) {
            return false;
        }
        final PackageManager pm = getPackageManager();
        final int callerUid;
        try {
            callerUid = pm.getPackageUid(CALLER_PACKAGE, 0);
        } catch (Exception error) {
            return false;
        }
        if (uid != callerUid) {
            return false;
        }
        try {
            // The service itself is protected by APP_CAPABILITY (a signature permission defined
            // by ArkAssistant), so the system only lets ArkAssistant-signed callers bind. The
            // Clock app itself is signed with the build test key, so do not compare the two
            // certificates; instead require that ArkAssistant actually holds the permission.
            return pm.checkPermission(PERMISSION, CALLER_PACKAGE) == PackageManager.PERMISSION_GRANTED;
        } catch (Exception error) {
            return false;
        }
    }

    private void handle(Message message) {
        final Messenger replyTo = message.replyTo;
        final Bundle data = message.getData();
        if (replyTo == null || data == null) {
            return;
        }
        final String id = data.getString("id");
        if (id == null) {
            return;
        }
        try {
            if (message.what != MSG_CALL) {
                throw new ApiError("Unsupported request");
            }
            if (!CAPABILITY.equals(data.getString("capability"))) {
                throw new ApiError("Unknown capability");
            }
            String argsText = data.getString("args");
            if (argsText == null) {
                argsText = "{}";
            }
            if (argsText.length() > MAX_ARGS_CHARS) {
                throw new ApiError("Arguments are too large");
            }
            final JSONObject args = new JSONObject(argsText);
            final String method = data.getString("method");
            if (method == null) {
                throw new ApiError("Missing method");
            }
            final String result;
            switch (method) {
                case "alarm_set":
                    result = alarmSet(args);
                    break;
                case "alarm_list":
                    result = alarmList(args);
                    break;
                case "alarm_delete":
                    result = alarmDelete(args);
                    break;
                case "timer_set":
                    result = timerSet(args);
                    break;
                case "timer_list":
                    result = timerList(args);
                    break;
                case "timer_cancel":
                    result = timerCancel(args);
                    break;
                case "stopwatch":
                    result = stopwatch(args);
                    break;
                default:
                    throw new ApiError("Unknown method");
            }
            if (result.length() > MAX_RESULT_CHARS) {
                throw new ApiError("Result is too large");
            }
            final Bundle reply = new Bundle();
            reply.putString("id", id);
            reply.putString("result", result);
            final Message out = Message.obtain(null, MSG_RESULT);
            out.setData(reply);
            replyTo.send(out);
        } catch (ApiError error) {
            sendError(replyTo, id, error.getMessage());
        } catch (Throwable error) {
            final Throwable cause = unwrap(error);
            final String detail = cause.getMessage() == null ? "" : cause.getMessage();
            Log.w(TAG, "clock request failed: " + cause.getClass().getSimpleName() +
                    (detail.isEmpty() ? "" : " (" + detail.substring(0, Math.min(detail.length(), 120)) + ")"));
            sendError(replyTo, id, cause instanceof ApiError ? cause.getMessage()
                    : detail.isEmpty() ? "Clock request failed" : "Clock request failed: " + detail);
        }
    }

    private void sendError(Messenger replyTo, String id, String message) {
        final Bundle reply = new Bundle();
        reply.putString("id", id);
        reply.putString("error", message == null || message.isEmpty() ? "Clock request failed" : message);
        reply.putBoolean("retryable", false);
        final Message out = Message.obtain(null, MSG_ERROR);
        out.setData(reply);
        try {
            replyTo.send(out);
        } catch (Exception ignored) {
            // Caller already gone.
        }
    }

    // ---- alarms ---------------------------------------------------------------------------

    private String alarmSet(JSONObject args) throws Exception {
        final int hour = args.optInt("hour", -1);
        final int minute = args.optInt("minute", -1);
        if (hour < 0 || hour > 23) throw new ApiError("hour must be 0 to 23");
        if (minute < 0 || minute > 59) throw new ApiError("minute must be 0 to 59");
        final String label = cleanText(args.optString("label", ""), 80);
        final boolean vibrate = args.optBoolean("vibrate", true);
        final List<Integer> isoDays = parseDays(args.optJSONArray("days"));

        final Class<?> alarmCls = cls(ALARM_CLASS);
        final Class<?> wdCls = cls(WEEKDAYS_CLASS);
        final Object weekdays;
        if (isoDays.isEmpty()) {
            weekdays = getStatic(wdCls, "NONE");
        } else {
            final int[] calendarDays = new int[isoDays.size()];
            for (int i = 0; i < calendarDays.length; i++) {
                calendarDays[i] = isoDays.get(i) % 7 + 1; // ISO Mon=1..Sun=7 -> Calendar Sun=1..Sat=7
            }
            weekdays = staticCall(wdCls, "fromCalendarDays", new Class<?>[]{int[].class}, (Object) calendarDays);
        }

        final ContentResolver cr = getContentResolver();
        final List<?> existing = listAlarms(cr, alarmCls);
        Object target = null;
        boolean updated = false;
        for (Object candidate : existing) {
            if (intField(candidate, "hour") == hour && intField(candidate, "minutes") == minute
                    && labelOf(candidate).equals(label) && weekdays.equals(getField(candidate, "daysOfWeek"))) {
                target = candidate;
                updated = true;
                break;
            }
        }
        if (target == null) {
            target = alarmCls.getDeclaredConstructor().newInstance();
        }
        setField(target, "hour", hour);
        setField(target, "minutes", minute);
        setField(target, "label", label);
        setField(target, "enabled", true);
        setField(target, "vibrate", vibrate);
        setField(target, "daysOfWeek", weekdays);
        setField(target, "deleteAfterUse", false);
        setField(target, "increasingVolume", false);

        final ContentValues values = (ContentValues) staticCall(alarmCls, "createContentValues",
                new Class<?>[]{alarmCls}, target);
        final long id;
        if (updated) {
            id = longField(target, "id");
            cr.update(alarmUri(id), values, null, null);
        } else {
            final Uri inserted = cr.insert(Uri.parse(ALARMS_URI), values);
            if (inserted == null) throw new ApiError("Could not save the alarm");
            id = ContentUris.parseId(inserted);
            setField(target, "id", id);
        }

        final Class<?> stateCls = cls(STATE_MANAGER_CLASS);
        final Class<?> instCls = cls(INSTANCE_CLASS);
        staticCall(stateCls, "deleteAllInstances", new Class<?>[]{Context.class, long.class}, this, id);
        final Object dataModel = dataModel();
        final Calendar now = (Calendar) call(dataModel, "getCalendar", new Class<?>[0]);
        final Object instance = call(target, "createInstanceAfter", new Class<?>[]{Calendar.class}, now);
        staticCall(instCls, "addInstance", new Class<?>[]{ContentResolver.class, instCls}, cr, instance);
        staticCall(stateCls, "registerInstance", new Class<?>[]{Context.class, instCls, boolean.class},
                this, instance, true);
        final Calendar fire = (Calendar) call(instance, "getAlarmTime", new Class<?>[0]);

        return new JSONObject()
                .put("ok", true)
                .put("action", updated ? "updated" : "created")
                .put("id", id)
                .put("hour", hour)
                .put("minute", minute)
                .put("label", label)
                .put("days", new JSONArray(isoDays))
                .put("repeating", !isoDays.isEmpty())
                .put("vibrate", vibrate)
                .put("next_trigger_at", fire.getTimeInMillis())
                .put("next_trigger_local", formatLocal(fire))
                .put("time_zone", TimeZone.getDefault().getID())
                .toString();
    }

    private String alarmList(JSONObject args) throws Exception {
        final boolean enabledOnly = args.optBoolean("enabled_only", false);
        final int limit = clamp(args.optInt("limit", 20), 1, 30);
        final Class<?> alarmCls = cls(ALARM_CLASS);
        final ContentResolver cr = getContentResolver();
        final List<?> all = listAlarms(cr, alarmCls);
        int enabledCount = 0;
        int total = 0;
        final List<JSONObject> rows = new ArrayList<>();
        for (Object alarm : all) {
            final boolean enabled = booleanField(alarm, "enabled");
            if (enabled) enabledCount++;
            if (enabledOnly && !enabled) continue;
            total++;
            rows.add(alarmJson(cr, alarm));
        }
        Collections.sort(rows, (left, right) -> {
            int cmp = Integer.compare(left.optInt("hour", 0), right.optInt("hour", 0));
            if (cmp != 0) return cmp;
            return Integer.compare(left.optInt("minute", 0), right.optInt("minute", 0));
        });
        final JSONArray list = new JSONArray();
        for (int i = 0; i < rows.size() && i < limit; i++) list.put(rows.get(i));
        return new JSONObject()
                .put("alarms", list)
                .put("count", list.length())
                .put("total", total)
                .put("enabled", enabledCount)
                .toString();
    }

    private String alarmDelete(JSONObject args) throws Exception {
        if (!args.has("id") || args.isNull("id")) throw new ApiError("Missing alarm id");
        final long id = args.optLong("id", -1L);
        if (id <= 0) throw new ApiError("Missing alarm id");
        final Class<?> alarmCls = cls(ALARM_CLASS);
        final ContentResolver cr = getContentResolver();
        final Object alarm = staticCall(alarmCls, "getAlarm", new Class<?>[]{ContentResolver.class, long.class}, cr, id);
        if (alarm == null) throw new ApiError("Alarm not found");
        final JSONObject deleted = new JSONObject()
                .put("id", id)
                .put("hour", intField(alarm, "hour"))
                .put("minute", intField(alarm, "minutes"))
                .put("label", labelOf(alarm));
        staticCall(cls(STATE_MANAGER_CLASS), "deleteAllInstances",
                new Class<?>[]{Context.class, long.class}, this, id);
        final int removed = cr.delete(alarmUri(id), null, null);
        if (removed <= 0) throw new ApiError("Alarm not found");
        return new JSONObject().put("ok", true).put("deleted", deleted).toString();
    }

    private JSONObject alarmJson(ContentResolver cr, Object alarm) throws Exception {
        final long id = longField(alarm, "id");
        final boolean enabled = booleanField(alarm, "enabled");
        final List<Integer> days = isoDays(getField(alarm, "daysOfWeek"));
        final JSONObject row = new JSONObject()
                .put("id", id)
                .put("hour", intField(alarm, "hour"))
                .put("minute", intField(alarm, "minutes"))
                .put("label", labelOf(alarm))
                .put("enabled", enabled)
                .put("vibrate", booleanField(alarm, "vibrate"))
                .put("days", new JSONArray(days))
                .put("repeating", !days.isEmpty());
        if (enabled) {
            try {
                final Class<?> instCls = cls(INSTANCE_CLASS);
                final Object instance = staticCall(instCls, "getNextUpcomingInstanceByAlarmId",
                        new Class<?>[]{ContentResolver.class, long.class}, cr, id);
                if (instance != null) {
                    final Calendar fire = (Calendar) call(instance, "getAlarmTime", new Class<?>[0]);
                    row.put("next_trigger_at", fire.getTimeInMillis());
                    row.put("next_trigger_local", formatLocal(fire));
                }
            } catch (Throwable ignored) {
                // Next instance is optional detail; the alarm itself is still listed.
            }
        }
        return row;
    }

    private List<?> listAlarms(ContentResolver cr, Class<?> alarmCls) throws Exception {
        return (List<?>) staticCall(alarmCls, "getAlarms",
                new Class<?>[]{ContentResolver.class, String.class, String[].class}, cr, null, new String[0]);
    }

    private Uri alarmUri(long id) {
        return ContentUris.withAppendedId(Uri.parse(ALARMS_URI), id);
    }

    // ---- timers ---------------------------------------------------------------------------

    private String timerSet(JSONObject args) throws Exception {
        final long total = timerSeconds(args);
        final String label = cleanText(args.optString("label", ""), 60);
        final Object dataModel = dataModel();
        final Class<?> timerCls = cls(TIMER_CLASS);
        final Object created = call(dataModel, "addTimer",
                new Class<?>[]{long.class, String.class, boolean.class}, total * 1000L, label, true);
        final int id = intField(created, "mId");
        final Class<?> serviceCls = cls(TIMER_SERVICE_CLASS);
        call(dataModel, "startTimer", new Class<?>[]{serviceCls, timerCls}, null, created);
        Object latest = call(dataModel, "getTimer", new Class<?>[]{int.class}, id);
        if (latest == null) latest = created;
        return timerJson(latest).put("ok", true).put("action", "started").toString();
    }

    private String timerList(JSONObject args) throws Exception {
        final int limit = clamp(args.optInt("limit", 10), 1, 20);
        final List<?> timers = (List<?>) call(dataModel(), "getTimers", new Class<?>[0]);
        final JSONArray list = new JSONArray();
        for (int i = 0; i < timers.size() && i < limit; i++) {
            list.put(timerJson(timers.get(i)));
        }
        return new JSONObject().put("timers", list).put("count", list.length()).put("total", timers.size()).toString();
    }

    private String timerCancel(JSONObject args) throws Exception {
        final Object dataModel = dataModel();
        final boolean all = args.optBoolean("all", false);
        final List<?> timers = (List<?>) call(dataModel, "getTimers", new Class<?>[0]);
        final List<Object> targets = new ArrayList<>();
        String message = null;
        if (all) {
            targets.addAll(timers);
            if (targets.isEmpty()) message = "No timers to cancel";
        } else if (args.has("id") && !args.isNull("id")) {
            final int id = args.optInt("id", -1);
            if (id < 0) throw new ApiError("Invalid timer id");
            final Object timer = call(dataModel, "getTimer", new Class<?>[]{int.class}, id);
            if (timer == null) throw new ApiError("Timer not found");
            targets.add(timer);
        } else if (timers.size() == 1) {
            targets.add(timers.get(0));
        } else if (timers.isEmpty()) {
            message = "No timers to cancel";
        } else {
            throw new ApiError("More than one timer exists; give the timer id or set all=true");
        }
        final Class<?> timerCls = cls(TIMER_CLASS);
        for (Object timer : targets) {
            call(dataModel, "removeTimer", new Class<?>[]{timerCls}, timer);
        }
        final JSONArray remaining = new JSONArray();
        final List<?> after = (List<?>) call(dataModel, "getTimers", new Class<?>[0]);
        for (Object timer : after) remaining.put(intField(timer, "mId"));
        final JSONObject out = new JSONObject()
                .put("ok", true)
                .put("cancelled", targets.size())
                .put("remaining_ids", remaining);
        if (message != null) out.put("message", message);
        return out.toString();
    }

    private JSONObject timerJson(Object timer) throws Exception {
        final String state = String.valueOf(getField(timer, "mState")).toLowerCase(Locale.ROOT);
        final long remainingMs = ((Number) call(timer, "getRemainingTime", new Class<?>[0])).longValue();
        final long lengthMs = longField(timer, "mLength");
        final long totalLengthMs = longField(timer, "mTotalLength");
        final long remainingSeconds = remainingMs <= 0 ? 0 : (remainingMs + 999) / 1000;
        final JSONObject out = new JSONObject()
                .put("id", intField(timer, "mId"))
                .put("label", String.valueOf(getField(timer, "mLabel")))
                .put("state", state)
                .put("seconds", lengthMs / 1000)
                .put("total_seconds", totalLengthMs / 1000)
                .put("remaining_seconds", remainingSeconds)
                .put("remaining_ms", Math.max(0L, remainingMs));
        if ("running".equals(state)) {
            out.put("expires_at", System.currentTimeMillis() + Math.max(0L, remainingMs));
        }
        return out;
    }

    private long timerSeconds(JSONObject args) throws ApiError {
        long total;
        if (args.has("duration_seconds") && !args.isNull("duration_seconds")) {
            total = args.optLong("duration_seconds", -1);
        } else {
            final long hours = args.optLong("hours", 0);
            final long minutes = args.optLong("minutes", 0);
            final long seconds = args.optLong("seconds", 0);
            if (hours < 0 || minutes < 0 || seconds < 0) {
                throw new ApiError("Timer fields must not be negative");
            }
            total = hours * 3600L + minutes * 60L + seconds;
        }
        if (total < 1) throw new ApiError("Timer must be at least 1 second");
        if (total > 86400L) throw new ApiError("Timer must be at most 24 hours");
        return total;
    }

    // ---- stopwatch ------------------------------------------------------------------------

    private String stopwatch(JSONObject args) throws Exception {
        final String action = args.optString("action", "status").trim().toLowerCase(Locale.ROOT);
        final Object dataModel = dataModel();
        final Class<?> swCls = cls(STOPWATCH_CLASS);
        boolean lapAdded = false;
        boolean lapRequested = false;
        switch (action) {
            case "start":
                call(dataModel, "startStopwatch", new Class<?>[0]);
                break;
            case "pause":
                call(dataModel, "pauseStopwatch", new Class<?>[0]);
                break;
            case "reset": {
                final Object swModel = getField(dataModel, "mStopwatchModel");
                final Object reset = getStatic(swCls, "RESET_STOPWATCH");
                call(swModel, "setStopwatch", new Class<?>[]{swCls}, reset);
                break;
            }
            case "lap": {
                lapRequested = true;
                final Object sw = call(dataModel, "getStopwatch", new Class<?>[0]);
                final boolean running = (Boolean) call(sw, "isRunning", new Class<?>[0]);
                if (!running) throw new ApiError("Stopwatch is not running");
                final Object lap = call(dataModel, "addLap", new Class<?>[0]);
                lapAdded = lap != null;
                break;
            }
            case "status":
                break;
            default:
                throw new ApiError("action must be start, pause, reset, lap or status");
        }
        final Object sw = call(dataModel, "getStopwatch", new Class<?>[0]);
        final String state = String.valueOf(getField(sw, "mState")).toLowerCase(Locale.ROOT);
        final long elapsed = ((Number) call(sw, "getTotalTime", new Class<?>[0])).longValue();
        final List<?> laps = (List<?>) call(dataModel, "getLaps", new Class<?>[0]);
        final JSONArray lapRows = new JSONArray();
        for (int i = 0; i < laps.size() && i < 10; i++) {
            final Object lap = laps.get(i);
            lapRows.put(new JSONObject()
                    .put("number", intField(lap, "mLapNumber"))
                    .put("lap_ms", longField(lap, "mLapTime"))
                    .put("total_ms", longField(lap, "mAccumulatedTime")));
        }
        final JSONObject out = new JSONObject()
                .put("ok", true)
                .put("action", action)
                .put("state", state)
                .put("running", "running".equals(state))
                .put("elapsed_ms", Math.max(0L, elapsed))
                .put("elapsed_seconds", Math.round(elapsed / 100.0) / 10.0)
                .put("laps_count", laps.size())
                .put("laps", lapRows);
        if (lapRequested) out.put("lap_added", lapAdded);
        return out.toString();
    }

    // ---- helpers --------------------------------------------------------------------------

    private static Class<?> cls(String name) throws Exception {
        try {
            return Class.forName(name);
        } catch (ClassNotFoundException error) {
            throw new ApiError("The Clock app data model is unavailable");
        }
    }

    private static Object dataModel() throws Exception {
        final Object model = getStatic(cls(DATA_MODEL_CLASS), "sDataModel");
        if (model == null) throw new ApiError("The Clock app data model is unavailable");
        return model;
    }

    private static Object call(Object target, String name, Class<?>[] types, Object... args) throws Exception {
        final Method method = target.getClass().getMethod(name, types);
        method.setAccessible(true);
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException error) {
            throw unwrapChecked(error);
        }
    }

    private static Object staticCall(Class<?> type, String name, Class<?>[] types, Object... args) throws Exception {
        final Method method = type.getMethod(name, types);
        method.setAccessible(true);
        try {
            return method.invoke(null, args);
        } catch (InvocationTargetException error) {
            throw unwrapChecked(error);
        }
    }

    private static Object getField(Object target, String name) throws Exception {
        final Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        final Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Object getStatic(Class<?> type, String name) throws Exception {
        final Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }

    private static int intField(Object target, String name) throws Exception {
        return ((Number) getField(target, name)).intValue();
    }

    private static long longField(Object target, String name) throws Exception {
        return ((Number) getField(target, name)).longValue();
    }

    private static boolean booleanField(Object target, String name) throws Exception {
        return (Boolean) getField(target, name);
    }

    private static String labelOf(Object alarm) throws Exception {
        final Object value = getField(alarm, "label");
        return value == null ? "" : value.toString();
    }

    private static List<Integer> isoDays(Object weekdays) throws Exception {
        final List<Integer> days = new ArrayList<>();
        if (weekdays == null) return days;
        final Class<?> cls = weekdays.getClass();
        for (int iso = 1; iso <= 7; iso++) {
            final int calendarDay = iso % 7 + 1;
            if ((Boolean) call(weekdays, "isBitOn", new Class<?>[]{int.class}, calendarDay)) days.add(iso);
        }
        return days;
    }

    private static List<Integer> parseDays(JSONArray array) throws ApiError {
        final List<Integer> days = new ArrayList<>();
        if (array == null) return days;
        if (array.length() > 7) throw new ApiError("days must contain at most 7 weekdays");
        for (int i = 0; i < array.length(); i++) {
            final Object raw = array.opt(i);
            int day = -1;
            if (raw instanceof Number) {
                day = ((Number) raw).intValue();
            } else if (raw != null) {
                final String text = raw.toString().trim().toLowerCase(Locale.ROOT);
                day = parseDayName(text);
            }
            if (day < 1 || day > 7) {
                throw new ApiError("days must use ISO weekdays: 1=Monday ... 7=Sunday");
            }
            if (!days.contains(day)) days.add(day);
        }
        Collections.sort(days);
        return days;
    }

    private static int parseDayName(String text) {
        switch (text) {
            case "mon": case "monday": case "周一": case "星期一": return 1;
            case "tue": case "tues": case "tuesday": case "周二": case "星期二": return 2;
            case "wed": case "wednesday": case "周三": case "星期三": return 3;
            case "thu": case "thur": case "thurs": case "thursday": case "周四": case "星期四": return 4;
            case "fri": case "friday": case "周五": case "星期五": return 5;
            case "sat": case "saturday": case "周六": case "星期六": return 6;
            case "sun": case "sunday": case "周日": case "周天": case "星期日": case "星期天": return 7;
            default:
                try {
                    return Integer.parseInt(text);
                } catch (NumberFormatException error) {
                    return -1;
                }
        }
    }

    private static String cleanText(String raw, int max) {
        if (raw == null) return "";
        final String cleaned = raw.replaceAll("[\\r\\n\\t\\u0000-\\u001f]+", " ")
                .replaceAll("\\s{2,}", " ").trim();
        return cleaned.length() <= max ? cleaned : cleaned.substring(0, max);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static String formatLocal(Calendar time) {
        final SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm EEE", Locale.getDefault());
        return format.format(new Date(time.getTimeInMillis()));
    }

    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while (current instanceof InvocationTargetException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static Exception unwrapChecked(Throwable error) {
        final Throwable cause = unwrap(error);
        if (cause instanceof RuntimeException) return (RuntimeException) cause;
        if (cause instanceof Error) throw (Error) cause;
        if (cause instanceof Exception) return (Exception) cause;
        return new ApiError(cause.getMessage() == null ? "Clock request failed" : cause.getMessage());
    }

    private static final class ApiError extends Exception {
        ApiError(String message) {
            super(message);
        }
    }
}
