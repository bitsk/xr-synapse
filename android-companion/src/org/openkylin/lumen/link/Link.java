// SPDX-License-Identifier: GPL-3.0-or-later
package org.openkylin.lumen.link;

import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.database.Cursor;
import android.graphics.*;
import android.graphics.drawable.Drawable;
import android.net.*;
import android.os.*;
import android.provider.*;
import android.util.Base64;
import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

public final class Link extends Service {
  static volatile Link current;
  private volatile String networkStage = "idle", networkError = "none";
  @Override protected void dump(FileDescriptor fd, PrintWriter out, String[] args) {
    out.println("link online=" + connected() + " auto=" + auto + " stage=" + networkStage
        + " error=" + networkError + " multi=" + multi.ready() + " displayStage=" + multi.stage);
  }
  private volatile boolean notices = true;
  private volatile String state = "未连接";
  private volatile boolean stopped;
  private volatile Wire session, candidate;
  private final Handler ui = new Handler(Looper.getMainLooper());
  private final ExecutorService network = Executors.newSingleThreadExecutor(),
                                tasks = Executors.newSingleThreadExecutor();
  private final Map<String, Endpoint> nearby = new LinkedHashMap<>();
  private final BlockingQueue<String> entered = new ArrayBlockingQueue<>(1);
  private volatile boolean watching, auto, pairing;
  private final java.util.concurrent.atomic.AtomicBoolean scanning = new java.util.concurrent.atomic.AtomicBoolean();
  static final int MAX_BATCH = 8;
  private final Deque<Transfer> waiting = new ArrayDeque<>();
  private boolean sending;
  String headName() { return getSharedPreferences("link", 0).getString("name", "我的头显"); }
  boolean projecting() { return projection != null; }
  boolean pairing() { return pairing; }
  private volatile Projection projection;
  Multi multi;
  boolean owns(Wire owner) { return owner!=null && owner==session && !stopped; }
  void feedback(String text) { inform(text); }
  void signal(Wire owner,JSONObject message) { signal(owner,message,null); }
  void signal(Wire owner,JSONObject message,Runnable delivered) {
    if (!owns(owner)) return;
    tasks.execute(() -> {
      if (!owns(owner)) return;
      try {
        owner.send(message);
        if (delivered!=null) ui.post(delivered);
      } catch (Exception ignored) {}
    });
  }
  void modeChanged() {
    signal(session, Wire.msg("op","mode","multiscreen",multi!=null && multi.ready()));
  }
  volatile int captureWidth, captureHeight;
  volatile String app = "";
  private volatile String pendingApp = "", clipboard = null;
  private volatile Wire appOwner;
  private final ArrayList<byte[]> headers = new ArrayList<>();
  private static final int MAX_FILE = 8 * 1024 * 1024;
  private Transfer offer, incoming;
  private final Set<String> receivedTransfers = new HashSet<>();
  private volatile String otpChallenge;
  private volatile long otpExpiry;
  private static class Endpoint {
    final Network wifi;
    final InetAddress address;
    final int pair, link;
    Endpoint(Network n, InetAddress a, int p, int l) {
      wifi = n;
      address = a;
      pair = p;
      link = l;
    }
  }
  private static class Transfer {
    String id, kind, name, digest;
    byte[] data;
    int size;
    ByteArrayOutputStream buffer;
    long expires = SystemClock.elapsedRealtime() + 120000;
  }
  static String status() {
    Link l = current;
    return l == null ? "未连接" : l.state;
  }
  boolean connected() {
    return session != null;
  }
  boolean controlling() {
    return connected() && watching && projection != null && !app.isEmpty();
  }
  @Override
  public IBinder onBind(Intent i) {
    return null;
  }
  @Override
  public void onCreate() {
    super.onCreate();
    current = this;
    multi=new Multi(this);
    getSystemService(NotificationManager.class)
        .createNotificationChannel(new NotificationChannel(
            "connection", "局域网连接", NotificationManager.IMPORTANCE_DEFAULT));
  }
  private Notification banner() {
    Intent i = new Intent(this, Home.class).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
    PendingIntent home = PendingIntent.getActivity(
        this, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    PendingIntent stop = PendingIntent.getService(
        this, 1, new Intent(this, Link.class).setAction("stop"), PendingIntent.FLAG_IMMUTABLE);
    return new Notification.Builder(this, "connection")
        .setSmallIcon(android.R.drawable.stat_sys_upload)
        .setContentTitle("灵犀手机互联")
        .setContentText(state)
        .setContentIntent(home)
        .setOngoing(true)
        .addAction(0, "断开", stop)
        .build();
  }
  private void inform(String text) {
    state = text;
    if (!stopped)
      getSystemService(NotificationManager.class).notify(1, banner());
  }
  @Override
  public int onStartCommand(Intent i, int flags, int seq) {
    if (i == null || "stop".equals(i.getAction())) {
      if (i != null) getSharedPreferences("link",0).edit().putBoolean("disconnected",true).apply();
      stopSelf();
      return START_NOT_STICKY;
    }
    startForeground(1, banner(),
        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            | (projection != null || "project".equals(i.getAction())
                    ? android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    : 0));
    switch (i.getAction()) {
      case "discover":
        if (!connected() && !pairing && !auto && scanning.compareAndSet(false,true))
          network.execute(() -> {
            try {
              scan();
              inform("发现 " + devices().length + " 台头显");
            } catch (Exception e) {
              inform("请连接同一 Wi-Fi");
            } finally {
              scanning.set(false);
            }
          });
        break;
      case "connect":
        if (!auto && !connected()) {
          auto = true;
          network.execute(this::reconnect);
        }
        break;
      case "end_project":
        endProjection(projection);
        break;
      case "share":
        if (i.getData() != null && "content".equals(i.getData().getScheme()))
          offerFile(i.getData());
        break;
      case "project":
        if (!connected() || projection != null)
          break;
        try {
          projection = new Projection(this, i.getParcelableExtra("grant"));
          inform("屏幕共享已开启");
          if (pendingApp.isEmpty()) signal(session,Wire.msg("op","mirror_start"));
          else openRequested(appOwner, pendingApp);
        } catch (Exception e) {
          inform("无法开启硬件投屏");
        }
        break;
    }
    return START_NOT_STICKY;
  }
  private void scan() throws Exception {
    Map<String,Endpoint> found = new LinkedHashMap<>();
    Set<InetAddress> seen = new HashSet<>();
    ConnectivityManager cm = getSystemService(ConnectivityManager.class);
    for (Network net : cm.getAllNetworks()) {
      NetworkCapabilities caps = cm.getNetworkCapabilities(net);
      LinkProperties lp = cm.getLinkProperties(net);
      if (caps == null || lp == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
          || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
        continue;
      try (DatagramSocket ds = new DatagramSocket(null)) {
        net.bindSocket(ds);
        ds.bind(new InetSocketAddress(0));
        ds.setSoTimeout(400);
        byte[] query = "LUMEN-PHONE/1".getBytes(StandardCharsets.US_ASCII);
        for (int pass = 0; pass < 3; pass++) {
          ds.send(new DatagramPacket(
              query, query.length, InetAddress.getByName("239.255.42.73"), 38764));
          long end = SystemClock.elapsedRealtime() + 400;
          while (SystemClock.elapsedRealtime() < end && found.size() < 16) {
            DatagramPacket reply = new DatagramPacket(new byte[160], 160);
            try {
              ds.receive(reply);
            } catch (SocketTimeoutException e) {
              break;
            }
            if (!Arrays.equals(query, Arrays.copyOf(reply.getData(), reply.getLength()))
                || lp.getRoutes().stream().noneMatch(
                    route -> !route.hasGateway() && route.matches(reply.getAddress()))
                || seen.size() >= 16 || !seen.add(reply.getAddress()))
              continue;
            String pin = getSharedPreferences("link", 0).getString("head", null);
            try (Wire probe = new Wire(net, reply.getAddress(), 38765, pin)) {
              probe.send(Wire.msg("op", "discover"));
              JSONObject meta = probe.read();
              String tag = meta.getString("instance");
              int port = meta.getInt("link");
              if (tag.matches("[a-f0-9]{6}") && port >= 0 && port <= 65535)
                found.put("Lumen " + tag, new Endpoint(net, reply.getAddress(), 38765, port));
            } catch (Exception refused) {
              // Other Wi-Fi peers can answer the presence probe.
            }
          }
        }
      }
    }
    synchronized (this) {
      nearby.clear();
      nearby.putAll(found);
    }
  }
  synchronized String[] devices() {
    return nearby.keySet().toArray(new String[0]);
  }
  void confirm(String digits) {
    if (pairing && digits.matches("[0-9]{6}"))
      entered.offer(digits);
  }
  void cancelPair() { entered.offer(""); }
  boolean pair(String label) {
    Endpoint ep;
    synchronized (this) {
      ep = nearby.get(label);
    }
    if (ep == null || connected() || pairing || auto)
      return false;
    entered.clear();
    pairing = true;
    network.execute(() -> {
      try (Wire w = new Wire(ep.wifi, ep.address, ep.pair, null)) {
        candidate = w;
        byte[] nonce = new byte[32];
        new SecureRandom().nextBytes(nonce);
        byte[] binding =
            ("Lumen Pair v1 " + w.local + " " + w.remote + " ").getBytes(StandardCharsets.US_ASCII);
        MessageDigest h = MessageDigest.getInstance("SHA-256");
        h.update(binding);
        h.update(nonce);
        String cert = Base64.encodeToString(
            Wire.identity().getCertificate(Wire.ALIAS).getEncoded(), Base64.NO_WRAP);
        w.send(Wire.msg("op", "commit", "cert", cert, "commit", Wire.hex(h.digest())));
        byte[] challenge = Base64.decode(w.read().getString("challenge"), Base64.DEFAULT);
        if (challenge.length != 32)
          throw new IOException();
        w.send(Wire.msg("nonce", Base64.encodeToString(nonce, Base64.NO_WRAP)));
        h.update(binding);
        h.update(challenge);
        h.update(nonce);
        String sas = String.format(Locale.ROOT, "%06d",
            Integer.toUnsignedLong(ByteBuffer.wrap(h.digest()).getInt()) % 1000000);
        inform("输入头显上显示的六位码");
        String input = entered.poll(75, TimeUnit.SECONDS);
        if (!sas.equals(input))
          throw new IOException();
        w.send(Wire.msg("op", "confirm"));
        w.socket.setSoTimeout(75000);
        inform("请在头显批准手机配对");
        if (!"paired".equals(w.read().getString("op")))
          throw new IOException();
        getSharedPreferences("link", 0).edit().putString("head", w.remote).putString("name", label).commit();
        inform("配对已完成");
        auto = true;
      } catch (Exception e) {
        inform("配对未完成");
      } finally {
        pairing = false;
        candidate = null;
        entered.clear();
      }
      if (auto)
        reconnect();
    });
    return true;
  }
  private void reconnect() {
    String pin = getSharedPreferences("link", 0).getString("head", null);
    if (pin == null) {
      auto = false;
      inform("请先配对");
      return;
    }
    while (auto && !stopped) {
      try {
        networkStage = "scan";
        scan();
        for (String k : devices()) {
          Endpoint ep;
          synchronized (this) {
            ep = nearby.get(k);
          }
          networkStage = "connect";
          try (Wire w = new Wire(ep.wifi, ep.address, ep.link, pin)) {
            w.send(Wire.msg("op", "hello", "battery", battery(), "name", Build.MODEL,"mirror",true,"multiscreen",multi.ready()));
            JSONObject hello = w.read();
            notices = hello.optBoolean("notices", true);
            if (!"linked".equals(hello.getString("op")))
              continue;
            session = w;
            getSharedPreferences("link", 0).edit().putString("name",k).apply();
            inform("头显已连接");
            networkStage = "catalogue";
            catalogue(w);
            networkStage = "linked";
            networkError = "none";
            w.socket.setSoTimeout(20000);
            while (!stopped && session == w) handle(w, w.read());
          } catch (Exception failure) {
            networkError = failure.getClass().getSimpleName();
          } finally {
            disconnect();
          }
        }
      } catch (Exception ignored) {
      }
      if (!stopped)
        inform("等待已配对头显");
      try {
        Thread.sleep(2000);
      } catch (InterruptedException e) {
        break;
      }
    }
  }
  private int battery() {
    return getSystemService(BatteryManager.class)
        .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
  }
  private void catalogue(Wire w) throws Exception {
    PackageManager pm = getPackageManager();
    Set<String> seen = new HashSet<>();
    List<ResolveInfo> entries = new ArrayList<>(pm.queryIntentActivities(
        new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0));
    ResolveInfo files = Launchers.files(pm);
    if (files != null) entries.add(files);
    for (ResolveInfo r : entries) {
      String pkg = r.activityInfo.packageName;
      if (!seen.add(pkg) || seen.size() > 384)
        continue;
      Bitmap b = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888);
      Drawable d = r.loadIcon(pm);
      d.setBounds(0, 0, 48, 48);
      d.draw(new Canvas(b));
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      b.compress(Bitmap.CompressFormat.PNG, 100, bytes);
      b.recycle();
      String label = r.loadLabel(pm).toString();
      w.send(Wire.msg("op", "app", "package", pkg, "label",
          label.substring(0, Math.min(64, label.length())), "png",
          Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)));
    }
    w.send(Wire.msg("op", "catalogue_end"));
  }
  private void handle(Wire w, JSONObject j) throws Exception {
    switch (j.getString("op")) {
      case "ping":
        w.send(Wire.msg("op", "pong", "battery", battery()));
        break;
      case "open":
        String pkg = j.getString("package");
        if (!pkg.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")
            || Launchers.forPackage(getPackageManager(), pkg) == null) {
          if (!pkg.equals("0mirror")) break;
        }
        pendingApp = pkg;
        appOwner = w;
        ui.post(() -> openRequested(w, pkg));
        break;
      case "open_virtual": {
        int stream=j.getInt("stream");
        String target=j.getString("package");
        ui.post(() -> multi.open(w,stream,target));
        break;
      }
      case "close_virtual": {
        int stream=j.getInt("stream");
        ui.post(() -> multi.close(w,stream));
        break;
      }
      case "stop_video":
        ui.post(() -> endProjection(projection));
        break;
      case "input":
        if (j.has("stream")) {
          int stream=j.getInt("stream");
          ui.post(() -> multi.input(w,stream,j.optJSONObject("event")));
          break;
        }
        if (controlling() && Touch.active != null)
          ui.post(() -> {
            if (session == w && Touch.active != null)
              Touch.active.input(this, j.optJSONObject("event"));
          });
        break;
      case "notifications":
        notices = j.getBoolean("enabled");
        break;
      case "otp_request":
        otpChallenge = j.getString("challenge");
        otpExpiry = SystemClock.elapsedRealtime() + 18000;
        prompt("otp", "头显请求验证码", "选择通知");
        break;
      case "approved":
        sendOffer(w, j);
        break;
      case "received":
        synchronized (this) {
          if (offer != null && sending && offer.id.equals(j.optString("id"))
              && offer.digest.equals(j.optString("sha256"))) {
            offer = null;
            sending = false;
            inform("已送达头显");
            advance(w);
          }
        }
        break;
      case "begin":
        beginIncoming(j);
        break;
      case "chunk":
        append(j);
        break;
      case "finish":
        finishIncoming(w, j);
        break;
      case "unlink":
        getSharedPreferences("link", 0).edit().clear().commit();
      case "disconnect":
        auto = false;
        w.close();
        stopSelf();
        break;
    }
  }
  private void openRequested(Wire owner, String pkg) {
    if (owner == null || owner != session || pkg.isEmpty() || !pkg.equals(pendingApp))
      return;
    if (projection == null) {
      inform("请开启投屏到头显");
      return;
    }
    if (getSystemService(KeyguardManager.class).isKeyguardLocked()) {
      inform("请先解锁手机");
      return;
    }
    if ("0mirror".equals(pkg)) { confirmLaunch(owner,pkg,0); return; }
    Intent launch = Launchers.forPackage(getPackageManager(), pkg);
    if (launch == null) return;
    try {
      startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    } catch (SecurityException denied) {
      inform("系统未允许在后台打开应用");
      return;
    }
    // Android may silently deny background activity launches. Acknowledge only a
    // matching foreground window when the user enabled the accessibility service.
    confirmLaunch(owner, pkg, 0);
  }
  private void confirmLaunch(Wire owner, String pkg, int attempt) {
    if (owner != session || projection == null || !pkg.equals(pendingApp)) return;
    if (!"0mirror".equals(pkg) && Touch.active != null && !Touch.active.foreground(pkg)) {
      if (attempt < 25) ui.postDelayed(() -> confirmLaunch(owner,pkg,attempt+1), 160);
      else inform("应用尚未打开，请检查后台启动权限");
      return;
    }
    pendingApp = "";
    app = pkg;
    tasks.execute(() -> {
      try {
        synchronized (headers) {
          if (session != owner || projection == null || !pkg.equals(app)) return;
          owner.send(Wire.msg("op", "opened", "package", pkg));
          for (byte[] b : headers) owner.send(2, b);
          watching = true;
        }
        Projection p = projection;
        if (p != null) p.keyframe();
      } catch (Exception ignored) {}
    });
  }
  void video(byte[] bytes, boolean config) throws Exception {
    synchronized (headers) {
      if (config) {
        if (headers.size() >= 3)
          headers.remove(0);
        headers.add(bytes);
      }
      Wire w = session;
      if (watching && w != null)
        w.send(2, bytes);
    }
  }
  void notice(String pkg, String text) {
    if (!notices) return;
    Wire w = session;
    if (w == null)
      return;
    String summary = text.replaceAll("[\\p{Cntrl}]", " ").trim();
    if (summary.length() > 100)
      summary = summary.substring(0, 100);
    final String bounded = summary;
    tasks.execute(() -> {
      try {
        if (session == w)
          w.send(Wire.msg("op", "notice", "package", pkg, "summary", bounded));
      } catch (Exception ignored) {
      }
    });
  }
  void offerText(String value) {
    byte[] data = value.getBytes(StandardCharsets.UTF_8);
    if (data.length > 0 && data.length <= 16384)
      queueOffer(session, "clipboard", "文本", data);
  }
  void offerFile(Uri uri) {
    Wire w = session;
    if (w == null)
      return;
    tasks.execute(() -> {
      try (Cursor c = getContentResolver().query(
               uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null);
           InputStream in = getContentResolver().openInputStream(uri)) {
        if (c == null || !c.moveToFirst() || in == null)
          return;
        String name = c.getString(0);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] block = new byte[32768];
        int n;
        while ((n = in.read(block)) != -1) {
          if (out.size() + n > MAX_FILE)
            throw new IOException();
          out.write(block, 0, n);
        }
        if (session == w)
          queueOffer(w, "file", name, out.toByteArray());
      } catch (Exception e) {
        inform("文件不可读取或超过 8 MiB");
      }
    });
  }
  private void queueOffer(Wire w, String kind, String name, byte[] data) {
    if (w == null)
      return;
    tasks.execute(() -> {
      try {
        if (session != w)
          return;
        Transfer t = new Transfer();
        t.kind = kind;
        t.name = name;
        t.data = data;
        t.size = data.length;
        t.id = UUID.randomUUID().toString();
        t.digest = Wire.hex(Wire.hash(data));
        synchronized (this) {
          if (session != w) return;
          if (waiting.size() + (offer == null ? 0 : 1) >= MAX_BATCH) {
            inform("发送队列已满");
            return;
          }
          waiting.addLast(t);
          advance(w);
        }

      } catch (Exception ignored) {
      }
    });
  }
  private synchronized void advance(Wire w) throws Exception {
    if (w != session || offer != null || waiting.isEmpty()) return;
    Transfer next = waiting.removeFirst();
    offer = next;
    next.expires = SystemClock.elapsedRealtime() + 90000;
    w.send(describe("offer", next));
    inform("等待头显审批");
    ui.postDelayed(() -> {
      if (stopped) return;
      tasks.execute(() -> {
        synchronized (this) {
          if (session != w || offer != next) return;
          offer = null;
          sending = false;
          inform("发送未获确认");
          try { advance(w); } catch (Exception ignored) {}
        }
      });
    },90000);
  }
  private JSONObject describe(String op, Transfer t) throws JSONException {
    return Wire.msg(
        "op", op, "kind", t.kind, "name", t.name, "size", t.size, "id", t.id, "sha256", t.digest);
  }
  private void sendOffer(Wire w, JSONObject j) throws Exception {
    Transfer t;
    synchronized (this) {
      t = offer;
      if (t == null || sending || !t.id.equals(j.getString("id")) || !t.digest.equals(j.getString("sha256"))
          || t.expires < SystemClock.elapsedRealtime())
        return;
      sending = true;
    }
    w.send(describe("begin", t));
    for (int i = 0; i < t.size; i += 32768)
      w.send(Wire.msg("op", "chunk", "id", t.id, "data",
          Base64.encodeToString(t.data, i, Math.min(32768, t.size - i), Base64.NO_WRAP)));
    w.send(Wire.msg("op", "finish", "id", t.id));
  }
  void shareOtp(String code) {
    String challenge = otpChallenge;
    Wire w = session;
    otpChallenge = null;
    if (w == null || challenge == null || SystemClock.elapsedRealtime() > otpExpiry
        || !code.matches("[0-9]{4,8}"))
      return;
    tasks.execute(() -> {
      try {
        if (session == w)
          w.send(Wire.msg("op", "otp", "challenge", challenge, "code", code));
      } catch (Exception ignored) {
      }
    });
  }
  boolean awaitingOtp() {
    return otpChallenge != null && SystemClock.elapsedRealtime() < otpExpiry && connected();
  }
  private void beginIncoming(JSONObject j) throws Exception {
    Transfer t = new Transfer();
    t.id = j.getString("id");
    t.kind = j.getString("kind");
    t.name = j.getString("name");
    t.size = j.getInt("size");
    t.digest = j.getString("sha256");
    if (incoming != null || !t.id.matches("[A-Za-z0-9-]{1,64}") || !t.digest.matches("[a-f0-9]{64}")
        || t.size < 0 || t.size > MAX_FILE
        || !(t.kind.equals("file") || t.kind.equals("clipboard") && t.size <= 16384)
        || t.name.length() > 200 || t.name.contains("/") || t.name.contains("\\")
        || t.name.startsWith(".") || t.name.isEmpty())
      throw new IOException();
    if (receivedTransfers.size() >= 1024 || !receivedTransfers.add(t.id))
      throw new IOException("duplicate transfer");
    t.buffer = new ByteArrayOutputStream();
    incoming = t;
  }
  private void append(JSONObject j) throws Exception {
    Transfer t = incoming;
    if (t == null || !t.id.equals(j.getString("id")) || t.expires < SystemClock.elapsedRealtime())
      throw new IOException();
    byte[] chunk = Base64.decode(j.getString("data"), Base64.DEFAULT);
    if (chunk.length > 32768 || t.buffer.size() + chunk.length > t.size)
      throw new IOException();
    t.buffer.write(chunk);
  }
  private void finishIncoming(Wire w, JSONObject j) throws Exception {
    Transfer t = incoming;
    incoming = null;
    if (t == null || !t.id.equals(j.getString("id")) || t.expires < SystemClock.elapsedRealtime())
      throw new IOException();
    byte[] data = t.buffer.toByteArray();
    if (data.length != t.size || !t.digest.equals(Wire.hex(Wire.hash(data))))
      throw new IOException();
    if (t.kind.equals("clipboard")) {
      clipboard = new String(data, StandardCharsets.UTF_8);
      prompt("copy", "头显发来剪贴板文本", "点按复制");
    } else {
      ContentValues v = new ContentValues();
      v.put(MediaStore.Downloads.DISPLAY_NAME, t.name);
      v.put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream");
      v.put(MediaStore.Downloads.RELATIVE_PATH, "Download/LumenLink/");
      v.put(MediaStore.Downloads.IS_PENDING, 1);
      Uri u = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
      if (u == null)
        throw new IOException();
      try {
        try (OutputStream out = getContentResolver().openOutputStream(u)) {
          out.write(data);
        }
        v.clear();
        v.put(MediaStore.Downloads.IS_PENDING, 0);
        if (getContentResolver().update(u, v, null, null) != 1)
          throw new IOException();
      } catch (Exception e) {
        getContentResolver().delete(u, null, null);
        throw e;
      }
    }
    w.send(Wire.msg("op", "received", "id", t.id, "sha256", t.digest));
  }
  void forget() {
    auto = false;
    getSharedPreferences("link", 0).edit().clear().commit();
    Wire w = session;
    tasks.execute(() -> {
      try {
        if (w != null)
          w.send(Wire.msg("op", "forget"));
      } catch (Exception ignored) {
      } finally {
        stopSelf();
      }
    });
  }
  private void prompt(String action, String title, String label) {
    Intent intent = new Intent(this,Home.class).setAction(action).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
    PendingIntent open = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE);
    getSystemService(NotificationManager.class).notify(action, 3,
        new Notification.Builder(this,"connection").setSmallIcon(android.R.drawable.ic_dialog_info)
          .setContentTitle(title).setContentText(label).setContentIntent(open)
          .setAutoCancel(true).setVisibility(Notification.VISIBILITY_PRIVATE).build());
  }
  synchronized void takeClipboard(Home a) {
    String v = clipboard;
    clipboard = null;
    if (v != null)
      a.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("灵犀", v));
  }
  void endProjection(Projection p) {
    if (p == null)
      return;
    ui.post(() -> {
      if (projection == p) {
        projection = null;
        watching = false;
        app = "";
        p.close();
        synchronized (headers) {
          headers.clear();
        }
        if (!stopped)
          startForeground(
              1, banner(), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        Wire w = session;
        if (w != null)
          tasks.execute(() -> {
            try {
              w.send(Wire.msg("op", "projection_stopped"));
            } catch (Exception ignored) {
            }
          });
      }
    });
  }
  private void disconnect() {
    Wire w = session;
    session = null;
    if (w != null)
      try {
        w.close();
      } catch (IOException ignored) {
      }
    watching = false;
    app = "";
    pendingApp = "";
    ui.post(() -> multi.clear());
    clipboard = null;
    otpChallenge = null;
    receivedTransfers.clear();
    incoming = null;
    synchronized (this) {
      waiting.clear();
      sending = false;
      offer = null;
    }
    getSystemService(NotificationManager.class).cancel("copy",3);
    getSystemService(NotificationManager.class).cancel("otp",3);
    endProjection(projection);
  }
  @Override
  public void onDestroy() {
    stopped = true;
    multi.destroy();
    auto = false;
    try {
      if (candidate != null)
        candidate.close();
    } catch (IOException ignored) {
    }
    disconnect();
    network.shutdownNow();
    tasks.shutdownNow();
    current = null;
    stopForeground(STOP_FOREGROUND_REMOVE);
    super.onDestroy();
  }
}
