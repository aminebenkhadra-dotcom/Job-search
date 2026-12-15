package com.radaremploi.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import androidx.work.Worker;
import androidx.work.WorkerParameters;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Une fois par jour : cherche les offres publiées aujourd'hui et prévient s'il y en a de nouvelles. */
public class AlertWorker extends Worker {
  static final String CHANNEL = "offres";
  private static final int MAX_COUNTRIES = 3;

  public AlertWorker(Context context, WorkerParameters params) {
    super(context, params);
  }

  @Override
  public Result doWork() {
    Context ctx = getApplicationContext();
    SharedPreferences prefs = ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
    String cfg = prefs.getString("config", "");
    if (cfg == null || cfg.isEmpty()) return Result.success();
    try {
      JSONObject c = new JSONObject(cfg);
      String key = c.optString("key");
      boolean own = "own".equals(c.optString("prov"));
      JSONArray queries = c.optJSONArray("queries");
      JSONArray countries = c.optJSONArray("countries");
      if (key.isEmpty() || queries == null || queries.length() == 0 || countries == null) return Result.success();

      Set<String> seen = new HashSet<>(prefs.getStringSet("seen", new HashSet<String>()));
      List<String> fresh = new ArrayList<>();
      Map<String, String> headers = new HashMap<>();
      if (own) {
        headers.put("x-api-key", key);
      } else {
        headers.put("X-RapidAPI-Key", key);
        headers.put("X-RapidAPI-Host", "jsearch.p.rapidapi.com");
      }
      String base = own ? "https://api.openwebninja.com/jsearch/search" : "https://jsearch.p.rapidapi.com/search";

      for (int i = 0; i < countries.length() && i < MAX_COUNTRIES; i++) {
        JSONObject co = countries.getJSONObject(i);
        String q = queries.getString(0) + " in " + co.optString("loc");
        String url = base + "?query=" + URLEncoder.encode(q, "UTF-8") + "&page=1&num_pages=1&date_posted=today&country="
            + co.optString("code").toLowerCase(Locale.ROOT);
        Net.Reply r = Net.call("GET", url, headers, null);
        if (r.status != 200) continue;
        JSONArray data = new JSONObject(r.body).optJSONArray("data");
        if (data == null) continue;
        for (int j = 0; j < data.length(); j++) {
          JSONObject job = data.optJSONObject(j);
          if (job == null) continue;
          String id = job.optString("job_id");
          String title = job.optString("job_title");
          if (id.isEmpty() || title.isEmpty() || seen.contains(id)) continue;
          seen.add(id);
          String employer = job.optString("employer_name");
          fresh.add(title + (employer.isEmpty() ? "" : " · " + employer) + " · " + co.optString("name"));
        }
      }

      if (seen.size() > 3000) seen = new HashSet<>(new ArrayList<>(seen).subList(0, 1500));
      prefs.edit().putStringSet("seen", seen).apply();
      if (!fresh.isEmpty()) announce(ctx, fresh, 1, "search", "aujourd'hui");
    } catch (Exception e) {
      /* on réessaiera au prochain passage, sans consommer davantage de requêtes */
    }
    return Result.success();
  }

  /** Canal des offres à 75 % et plus : notification immédiate, avec son. */
  static final String CH_STRONG = "fortes";
  /** Canal des autres offres quand l'utilisateur les veut discrètes. */
  static final String CH_QUIET = "discretes";

  /** Annonce de nouvelles offres ; la toucher ouvre l'appli sur l'onglet indiqué. */
  static void announce(Context ctx, List<String> fresh, int notifId, String tab, String label) {
    int n = fresh.size();
    notify(ctx, fresh, notifId, tab, n == 1 ? "1 nouvelle offre " + label : n + " nouvelles offres " + label);
  }

  static void notify(Context ctx, List<String> fresh, int notifId, String tab, String title) {
    notify(ctx, fresh, notifId, tab, title, CHANNEL);
  }

  /** Au-delà, les offres restantes ne sont visibles que dans le résumé du groupe. */
  private static final int MAX_PER_OFFER = 8;

  /**
   * Une notification par offre (id, titre, entreprise · lieu) : la toucher ouvre directement cette offre.
   * Plusieurs offres sont regroupées sous un résumé qui, lui, ouvre l'onglet.
   */
  static void notifyOffers(Context ctx, List<String[]> offers, int groupId, String tab, String groupTitle, String channel) {
    if (offers.isEmpty()) return;
    NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
    if (nm == null) return;
    ensureChannel(nm, channel);
    String group = "offres-" + groupId;
    boolean grouped = offers.size() > 1;
    for (int i = 0; i < offers.size() && i < MAX_PER_OFFER; i++) {
      String[] o = offers.get(i);
      String id = o[0];
      int nid = id.isEmpty() ? groupId : 1000 + (id.hashCode() & 0x7ffff);
      Intent open = new Intent(ctx, MainActivity.class);
      open.putExtra("tab", tab);
      if (!id.isEmpty()) open.putExtra("offer", id);
      open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
      PendingIntent pi = PendingIntent.getActivity(ctx, nid, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
      Notification.Builder b = builder(ctx, channel)
          .setContentTitle(o[1])
          .setContentText(o[2])
          .setContentIntent(pi)
          .setAutoCancel(true);
      if (grouped) {
        b.setGroup(group);
        if (Build.VERSION.SDK_INT >= 26) b.setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY);
      }
      post(nm, nid, b);
    }
    if (!grouped) return;
    Intent open = new Intent(ctx, MainActivity.class);
    open.putExtra("tab", tab);
    open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    PendingIntent pi = PendingIntent.getActivity(ctx, groupId, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    Notification.InboxStyle inbox = new Notification.InboxStyle();
    for (int i = 0; i < offers.size() && i < 5; i++) inbox.addLine(offers.get(i)[1]);
    if (offers.size() > MAX_PER_OFFER) inbox.setSummaryText("Les autres sont dans l'appli");
    Notification.Builder s = builder(ctx, channel)
        .setContentTitle(groupTitle)
        .setContentText(offers.get(0)[1])
        .setStyle(inbox)
        .setGroup(group)
        .setGroupSummary(true)
        .setContentIntent(pi)
        .setAutoCancel(true);
    if (Build.VERSION.SDK_INT >= 26) s.setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY);
    post(nm, groupId, s);
  }

  private static void ensureChannel(NotificationManager nm, String channel) {
    if (Build.VERSION.SDK_INT < 26) return;
    if (CH_STRONG.equals(channel)) {
      nm.createNotificationChannel(new NotificationChannel(CH_STRONG, "Offres à 75 % et plus", NotificationManager.IMPORTANCE_HIGH));
    } else if (CH_QUIET.equals(channel)) {
      nm.createNotificationChannel(new NotificationChannel(CH_QUIET, "Autres offres (discrètes)", NotificationManager.IMPORTANCE_LOW));
    } else {
      nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Nouvelles offres", NotificationManager.IMPORTANCE_DEFAULT));
    }
  }

  private static Notification.Builder builder(Context ctx, String channel) {
    Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(ctx, channel) : new Notification.Builder(ctx);
    if (Build.VERSION.SDK_INT < 26) {
      if (CH_STRONG.equals(channel)) b.setPriority(Notification.PRIORITY_HIGH).setDefaults(Notification.DEFAULT_ALL);
      else if (CH_QUIET.equals(channel)) b.setPriority(Notification.PRIORITY_LOW);
    }
    return b.setSmallIcon(android.R.drawable.ic_menu_search);
  }

  private static void post(NotificationManager nm, int id, Notification.Builder b) {
    try {
      nm.notify(id, b.build());
    } catch (SecurityException e) {
      /* notifications refusées par l'utilisateur */
    }
  }

  /** Affiche une notification (titre, puis jusqu'à 5 lignes) qui ouvre l'appli sur l'onglet indiqué. */
  static void notify(Context ctx, List<String> fresh, int notifId, String tab, String title, String channel) {
    if (fresh.isEmpty()) return;
    NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
    if (nm == null) return;
    if (Build.VERSION.SDK_INT >= 26) {
      if (CH_STRONG.equals(channel)) {
        nm.createNotificationChannel(new NotificationChannel(CH_STRONG, "Offres à 75 % et plus", NotificationManager.IMPORTANCE_HIGH));
      } else if (CH_QUIET.equals(channel)) {
        nm.createNotificationChannel(new NotificationChannel(CH_QUIET, "Autres offres (discrètes)", NotificationManager.IMPORTANCE_LOW));
      } else {
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Nouvelles offres", NotificationManager.IMPORTANCE_DEFAULT));
      }
    }
    Intent open = new Intent(ctx, MainActivity.class);
    open.putExtra("tab", tab);
    open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    PendingIntent pi = PendingIntent.getActivity(ctx, notifId, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

    StringBuilder lines = new StringBuilder();
    for (int i = 0; i < fresh.size() && i < 5; i++) {
      if (i > 0) lines.append('\n');
      lines.append(fresh.get(i));
    }
    Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(ctx, channel) : new Notification.Builder(ctx);
    if (Build.VERSION.SDK_INT < 26) {
      if (CH_STRONG.equals(channel)) {
        b.setPriority(Notification.PRIORITY_HIGH).setDefaults(Notification.DEFAULT_ALL);
      } else if (CH_QUIET.equals(channel)) {
        b.setPriority(Notification.PRIORITY_LOW);
      }
    }
    b.setSmallIcon(android.R.drawable.ic_menu_search)
        .setContentTitle(title)
        .setContentText(fresh.get(0))
        .setStyle(new Notification.BigTextStyle().bigText(lines.toString()))
        .setContentIntent(pi)
        .setAutoCancel(true);
    try {
      nm.notify(notifId, b.build());
    } catch (SecurityException e) {
      /* notifications refusées par l'utilisateur */
    }
  }
}
