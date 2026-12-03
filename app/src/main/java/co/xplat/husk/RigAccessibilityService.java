// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 xplat <https://xplat.co>

package co.xplat.husk;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.app.ActivityOptions;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.util.SparseArray;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// A11y-service for den samlede rig. Afledt af DexRPC's TapService. Den eksponerer SAMME
// loopback-RPC paa 127.0.0.1:8127 med BYTE-IDENTISK protokol som DexRPC -> appen er en
// drop-in DexRPC-superset, saa den slankede meeting-camera-overbygning (lib.sh::dex) koerer
// UAENDRET ovenpaa appen i stedet for dextap. Samme service driver desuden WD-recovery
// IN-PROCESS (port af wd-up.sh) via de samme node-operationer - een motor, een sti.
//
// SIKKERHED (samme accepterede risiko som DexRPC, se README "Sikkerhed"): 8127-socketten
// binder KUN 127.0.0.1, aldrig en netvaerks-adresse. Enhver lokal app med INET kan naa den og
// tappe/klikke/laese alle displays - accepteret paa en enkelt-formaals rig med kontrolleret
// app-saet, hvor fjernfladen daekkes af Tailscale-ACL. HTTP-fladen (/wd, /stream) er desuden
// token+Tailscale-gated. Bliver app-miljoeet mindre betroet: tilfoej en delt token i protokollen.
public class RigAccessibilityService extends AccessibilityService {
    static final String TAG = "Husk";
    static final int TCP_PORT = 8127;   // bind KUN 127.0.0.1 - se sikkerhedsnoten ovenfor

    private Handler mainHandler;
    private boolean serverStarted = false;
    private volatile boolean serverRunning = false;
    private ServerSocket tcpServer;

    interface Job { String run() throws Exception; }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        mainHandler = new Handler(Looper.getMainLooper());
        Rig.a11y = this;
        if (!serverStarted) { serverStarted = true; startTcpServer(); }
        Log.i(TAG, "a11y connected (8127-RPC + in-process WD-recovery klar)");
    }

    // ---------------- engine.rpc: loopback-RPC 127.0.0.1:8127 (DexRPC-superset, drop-in) ----------------
    //
    // Een kommando pr. forbindelse, linjebaseret; svar afsluttes med "\n" og luk. Protokollen er
    // identisk med DexRPC's TapService, saa meeting-camera-shellens dex()/dex_ok() virker uaendret.
    // Kommandoer: ping, displays, rotation, tap, swipe, find, click, state, gettext, dump, launch,
    // scroll, global. Node-ops broer til main via onMain (a11y-API kraever main-traad).

    private void startTcpServer() {
        serverRunning = true;
        Thread th = new Thread(new Runnable() {
            public void run() {
                // WATCHDOG: ydre loop re-binder + genstarter accept-loopet hvis det doer, saa 8127
                // ALDRIG forsvinder permanent ved en transient fejl (laering fra incident 2026-06-19:
                // en doed motor uden remote-vej er fatal). Stopper kun naar serverRunning=false (onDestroy).
                while (serverRunning) {
                    ServerSocket ss = null;
                    // Bind med SO_REUSEADDR + retry (TIME_WAIT-handoff fra en tidligere ejer af 8127).
                    for (int attempt = 0; attempt < 12 && ss == null && serverRunning; attempt++) {
                        try {
                            ss = new ServerSocket();
                            ss.setReuseAddress(true);
                            ss.bind(new java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), TCP_PORT), 8);
                        } catch (Throwable t) {
                            ss = null;
                            if (attempt == 0) Log.w(TAG, "8127 optaget - retry", t);
                            try { Thread.sleep(5000); } catch (InterruptedException ie) { return; }
                        }
                    }
                    if (ss == null) {
                        Log.e(TAG, "kunne ikke binde 8127 - venter og proever igen (HTTP/WD virker imens)");
                        try { Thread.sleep(5000); } catch (InterruptedException ie) { return; }
                        continue;   // watchdog: bliv ved med at proeve
                    }
                    tcpServer = ss;
                    Log.i(TAG, "tcp socket up: 127.0.0.1:" + TCP_PORT);
                    try {
                        while (serverRunning) {
                            Socket c = ss.accept();
                            try { c.setSoTimeout(5000); serve(c.getInputStream(), c.getOutputStream()); }
                            catch (Throwable t) { Log.e(TAG, "serve(tcp)", t); }
                            finally { try { c.close(); } catch (Throwable ig) { } }
                        }
                    } catch (Throwable t) {
                        Log.e(TAG, "tcp accept-loop doede - watchdog re-binder", t);
                    } finally {
                        try { ss.close(); } catch (Throwable ig) { }
                    }
                    if (serverRunning) { try { Thread.sleep(2000); } catch (InterruptedException ie) { return; } }
                }
            }
        }, "rig-rpc-tcp");
        th.setDaemon(true);
        th.start();
    }

    private void serve(InputStream in, OutputStream out) throws Exception {
        BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        String line = r.readLine();
        String resp = (line == null) ? "ERR empty" : handleRpc(line.trim());
        out.write((resp + "\n").getBytes("UTF-8"));
        out.flush();
    }

    private String handleRpc(String line) {
        if (line.length() == 0) return "ERR empty";
        final String[] tok = line.split("\\s+");
        final String cmd = tok[0];
        try {
            if (cmd.equals("ping")) return "PONG";
            if (cmd.equals("displays")) {
                return onMain(new Job() { public String run() { return listDisplays(); } }, 2000, false);
            }
            if (cmd.equals("rotation")) {
                final int d = Integer.parseInt(tok[1]);
                return onMain(new Job() { public String run() { return rotationOf(d); } }, 2000, false);
            }
            if (cmd.equals("tap")) {
                int x = Integer.parseInt(tok[1]), y = Integer.parseInt(tok[2]), d = Integer.parseInt(tok[3]);
                int dur = tok.length > 4 ? Integer.parseInt(tok[4]) : 60;
                return doGesture(x, y, -1, -1, d, dur);
            }
            if (cmd.equals("swipe")) {
                int x = Integer.parseInt(tok[1]), y = Integer.parseInt(tok[2]);
                int x2 = Integer.parseInt(tok[3]), y2 = Integer.parseInt(tok[4]), d = Integer.parseInt(tok[5]);
                int dur = tok.length > 6 ? Integer.parseInt(tok[6]) : 200;
                return doGesture(x, y, x2, y2, d, dur);
            }
            if (cmd.equals("dump")) {
                final int d = Integer.parseInt(tok[1]);
                return onMain(new Job() { public String run() { return dumpDisplay(d); } }, 6000);
            }
            if (cmd.equals("find") || cmd.equals("click") || cmd.equals("state") || cmd.equals("gettext")) {
                String rest = line.substring(cmd.length()).trim();   // "<d> <regex...>"
                int sp = rest.indexOf(' ');
                final int d = Integer.parseInt(sp < 0 ? rest : rest.substring(0, sp));
                final String pat = sp < 0 ? "" : rest.substring(sp + 1).trim();
                if (pat.length() == 0) return "ERR no-pattern";
                final Pattern pattern = Pattern.compile(pat, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
                final String op = cmd;
                return onMain(new Job() {
                    public String run() {
                        AccessibilityNodeInfo n = findNode(d, pattern);
                        if (op.equals("state")) return n != null ? "1" : "0";
                        if (n == null) return "NONE";
                        if (op.equals("click")) return performClick(n);
                        if (op.equals("gettext")) {
                            CharSequence t = n.getText();
                            if (t != null && t.length() > 0) return t.toString();
                            CharSequence dd = n.getContentDescription();
                            return dd != null ? dd.toString() : "";
                        }
                        Rect r = new Rect();
                        n.getBoundsInScreen(r);
                        return ((r.left + r.right) / 2) + " " + ((r.top + r.bottom) / 2);
                    }
                }, 6000);
            }
            if (cmd.equals("launch")) {
                final int d = Integer.parseInt(tok[1]);
                final String action = tok[2];
                final String data = tok.length > 3 ? tok[3] : null;
                final String pkg = tok.length > 4 ? tok[4] : null;
                return onMain(new Job() { public String run() { return doLaunch(d, action, data, pkg); } }, 4000, false);
            }
            if (cmd.equals("text")) {   // skriv tekst i det fokuserede felt (browser-tastatur -> /control //controlhw)
                final String s = line.length() > 5 ? line.substring(5) : "";   // alt efter "text "
                return onMain(new Job() { public String run() { return doSetText(s); } }, 4000);
            }
            if (cmd.equals("enter")) {  // IME-handling (send/soeg/newline) paa det fokuserede felt
                return onMain(new Job() { public String run() { return doImeEnter(); } }, 4000);
            }
            if (cmd.equals("wake")) { return wakeScreen(); }   // vaek display 0 (telefonskaermen) remote
            if (cmd.equals("scroll")) {
                final int d = Integer.parseInt(tok[1]);
                final boolean back = tok.length > 2 && tok[2].startsWith("b");
                return onMain(new Job() { public String run() { return doScrollRpc(d, back); } }, 4000);
            }
            if (cmd.equals("global")) {
                final String name = tok.length > 1 ? tok[1] : "";
                return onMain(new Job() { public String run() { return doGlobal(name); } }, 3000, false);
            }
            if (cmd.equals("devoptions")) {   // aktiver Udviklerindstillinger (7-tap) via a11y; 'probe' = kun navigation
                final boolean probe = tok.length > 1 && tok[1].equals("probe");
                return ensureDeveloperOptions(probe) ? (probe ? "OK found" : "OK enabled") : "ERR not-enabled";
            }
        } catch (Exception e) {
            return "ERR " + e;
        }
        return "ERR unknown:" + cmd;
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) { }
    @Override public void onInterrupt() { }

    @Override
    public void onDestroy() {
        if (Rig.a11y == this) Rig.a11y = null;
        serverRunning = false;
        if (tcpServer != null) { try { tcpServer.close(); } catch (Exception e) { } }
        super.onDestroy();
    }

    // ---------------- main-thread bridge (node-ops skal koere paa main) ----------------

    private String onMain(final Job job, final long timeoutMs) { return onMain(job, timeoutMs, true); }

    // keepFresh: KUN node-laese-ops (dump/find/click/state/gettext/scroll + text/enter via inputFocus) behoever
    // en frisk AccessibilityCache. Ren navigation (launch/global/displays/rotation) skal IKKE arme den brede
    // maske (invariant B): under en aktiv control-session med mange home/back/launch ville masken ellers staa
    // permanent bred -> content-event-bombardement (Discords video-UI) = den CPU invarianten skal undgaa.
    private String onMain(final Job job, final long timeoutMs, boolean keepFresh) {
        if (keepFresh) keepCacheFresh();   // (daekker scroll-then-read i recovery)
        final String[] box = new String[1];
        final CountDownLatch latch = new CountDownLatch(1);
        mainHandler.post(new Runnable() {
            public void run() {
                try { box[0] = job.run(); }
                catch (Throwable t) { box[0] = "ERR " + t; Log.e(TAG, "job", t); }
                finally { latch.countDown(); }
            }
        });
        try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) return "ERR timeout";
        } catch (InterruptedException e) {
            return "ERR interrupted";
        }
        return box[0] == null ? "ERR null" : box[0];
    }

    // ---------------- offentlige op'er (samme semantik som DexRPC, brugt af WD-recovery) ----------------

    String stateD(final int d, final String regex) {   // "1" hvis node matcher, ellers "0"
        final Pattern p = Pattern.compile(regex, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        return onMain(new Job() { public String run() { return findNode(d, p) != null ? "1" : "0"; } }, 6000);
    }

    String clickD(final int d, final String regex) {
        final Pattern p = Pattern.compile(regex, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        return onMain(new Job() { public String run() {
            AccessibilityNodeInfo n = findNode(d, p);
            return n == null ? "NONE" : performClick(n);
        } }, 6000);
    }

    // Checkbox-tilstand for foerste node der matcher regex: "1"=TIL, "0"=FRA, "?"=ingen checkable node, "NONE"=ikke fundet.
    // Bruges til at saette en checkbox IDEMPOTENT (klik kun hvis bekraeftet FRA), saa et blindt/dobbelt klik
    // ikke slukker en allerede-TIL box.
    String isCheckedD(final int d, final String regex) {
        final Pattern p = Pattern.compile(regex, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        return onMain(new Job() { public String run() {
            AccessibilityNodeInfo n = findNode(d, p);
            if (n == null) return "NONE";
            AccessibilityNodeInfo c = n; int g = 0;
            while (c != null && !c.isCheckable() && g < 25) { c = c.getParent(); g++; }
            if (c != null && c.isCheckable()) return c.isChecked() ? "1" : "0";
            return "?";
        } }, 6000);
    }

    // Tap "Start nu"/"Start now" i MediaProjection-samtykke-dialogen, saa skaermdeling kan etableres
    // hands-free (permanent efter boot). Tikker "Vis ikke igen" een gang foerst hvis den findes (Android
    // 9 husker da samtykket). Retry mens dialogen dukker op. Koeres paa arbejder-traad (klik broer til main).
    String acceptScreenConsent() {
        boolean ticked = false;
        for (int i = 0; i < 14; i++) {
            if (!ticked) {
                String dnt = clickD(0, "don.?t show again|vis ikke igen");
                if (dnt != null && !dnt.equals("NONE")) ticked = true;
            }
            String r = clickD(0, "start now|start nu");
            if (r != null && !r.equals("NONE")) return r;   // knap fundet + klik forsoegt
            sleep(500);
        }
        return "NONE";
    }

    // Her sad indtil 1.1 tre metoder der KUN fandtes for den indbyggede opdatering: bring appen i
    // forgrunden, og lad a11y auto-tappe systemets install-samtykke. Hele den vej er fjernet
    // (F-Droid-fund 3-9), saa de tre var doed kode - og netop a11y-auto-tap af en systemdialog er den
    // adfaerd fundet handler om. Navnene staar med vilje IKKE her: H1's lukke-betingelse er et grep
    // efter fravaer, og en gravsten der citerer det fjernede ville faelde sin egen kur (maaleregel
    // 405). Slaa dem op i git-historikken foer 1.1 hvis en senere udgave faar brug for dem.

    // Vaek + hold display 0 (telefonskaermen) taendt ~120s. Blev indfoert for at gore en fjern-udloest
    // install-dialog synlig og tap-bar; siden 1.1 er den kun /wake's motor.
    // SCREEN_BRIGHT_WAKE_LOCK er deprecated men taender stadig skaermen; ACQUIRE_CAUSES_WAKEUP vaekker fra slukket.
    private android.os.PowerManager.WakeLock screenWakeLock = null;
    String wakeScreen() {
        try {
            if (screenWakeLock == null) {
                android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
                screenWakeLock = pm.newWakeLock(
                        android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK | android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP | android.os.PowerManager.ON_AFTER_RELEASE,
                        "husk:wake");
                screenWakeLock.setReferenceCounted(false);   // ETT lock; gen-acquire nulstiller blot timeouten
            }
            screenWakeLock.acquire(120000);   // auto-release efter 120s (ikke-ref-taellet -> ingen stak af overlappende locks)
            return "OK";
        } catch (Throwable t) { return "ERR " + t; }
    }

    // ---------------- Settings-guard (safety for the Settings-driving routines) ----------------
    //
    // ensureDeveloperOptions / recoverWirelessDebugging / startWdPairing drive the Settings UI by
    // regex-matching on-screen text. Without a guard, findNode/findScrollable see EVERY window on the
    // display, so if Settings did not come to the front (locked screen, another app on top, slow
    // launch) the engine scrolls and taps whatever IS on screen for 10+ rounds and then reports
    // "not found". Seen 2026-09-19 on a Moto G 5G (2022): a stacked /pair + /wd + AdbForward-triggered
    // recovery toggled Developer options OFF and left the phone tapping itself.
    //
    // The guard: wake the screen, refuse to run behind a keyguard, wait for a Settings window to
    // actually be in front, and restrict all node/scroll lookups to that package for the duration.
    static final String SETTINGS_PKG = "com.android.settings";
    private volatile String windowPkgFilter = null;   // non-null -> windowsForDisplay only returns this package

    // Returns null if it is safe to drive Settings, else a short reason. Never taps anything.
    String settingsPreflight() {
        wakeScreen();
        sleep(500);
        try {
            KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
            if (km != null && km.isKeyguardLocked()) return "screen locked";
        } catch (Throwable t) { Log.w(TAG, "settingsPreflight keyguard", t); }
        return null;
    }

    // Poll (up to ~6s) until a window whose root belongs to Settings is present on display d.
    boolean awaitSettingsWindow(final int d) {
        for (int i = 0; i < 12; i++) {
            String r = onMain(new Job() { public String run() {
                List<AccessibilityWindowInfo> wins = rawWindowsForDisplay(d);
                if (wins == null) return "0";
                for (int j = 0; j < wins.size(); j++) {
                    AccessibilityWindowInfo w = wins.get(j);
                    if (w == null) continue;
                    AccessibilityNodeInfo root = w.getRoot();
                    if (root == null) continue;
                    CharSequence p = root.getPackageName();
                    if (p != null && SETTINGS_PKG.contentEquals(p)) return "1";
                }
                return "0";
            } }, 3000);
            if ("1".equals(r)) return true;
            sleep(500);
        }
        Log.w(TAG, "settings-guard: Settings never came to the front on display " + d + " - aborting, no taps");
        return false;
    }


    String gettextD(final int d, final String regex) {  // returnerer foerste match-tekst eller "NONE"
        final Pattern p = Pattern.compile(regex, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        return onMain(new Job() { public String run() {
            return matchText(d, p);
        } }, 6000);
    }

    String scrollD(final int d) {
        return onMain(new Job() { public String run() {
            AccessibilityNodeInfo s = findScrollable(d);
            if (s == null) return "NONE";
            boolean ok = s.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
            return ok ? "OK" : "ERR scroll-false";
        } }, 4000);
    }

    String launchD(final int d, final String action) {
        return onMain(new Job() { public String run() {
            try {
                Intent intent = new Intent(action);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ActivityOptions opts = ActivityOptions.makeBasic();
                opts.setLaunchDisplayId(d);
                startActivity(intent, opts.toBundle());
                return "OK";
            } catch (Throwable t) { return "ERR " + t; }
        } }, 4000);
    }

    // ---------------- dynamisk event-maske (frisk a11y-cache KUN under recovery) ----------------
    //
    // Steady-state-masken er smal (kun TYPE_WINDOW_STATE_CHANGED, sat i accessibilityconfig.xml), saa
    // servicen er billig 24/7 - et permanent abonnement paa TYPE_WINDOW_CONTENT_CHANGED gav 40% husk-CPU
    // + Discord-hak (Discords video-UI fyrer indholds-events uafbrudt). Men WD-recovery/dev-options SCROLLER
    // i Settings, og uden friske content-events invaliderer AccessibilityCache ikke -> stateD efter en scroll
    // laeser FOER-scroll-skaermen (v0.9.15-bug). Android 12 (API 31) har ingen clearCache(), saa vi UDVIDER
    // masken midlertidigt under recovery og snaevrer ind igen bagefter. Ref-taelles, saa nestede kald
    // (recoverWirelessDebugging -> ensureDeveloperOptions) ikke snaevrer for tidligt. Best-effort: fejler
    // setServiceInfo, degraderer recovery til foer-v0.9.15 (kan scrolle forbi) - ALDRIG til breakage.
    private static final int EVENTS_NARROW = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED;
    private static final int EVENTS_WIDE = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED | AccessibilityEvent.TYPE_WINDOWS_CHANGED;
    private volatile long wideUntilMs = 0;
    private final Runnable narrowTask = new Runnable() { public void run() {
        if (android.os.SystemClock.uptimeMillis() >= wideUntilMs) applyEventTypes(EVENTS_NARROW);
        else mainHandler.postDelayed(this, 1000);
    } };

    // Hold AccessibilityCache frisk i et kort vindue (5s) efter ENHVER a11y-operation. Kaldes fra onMain,
    // som BAADE in-process WD-recovery (stateD/scrollD/...) OG shell-drevet wd-up.sh (RPC scroll/state/gettext)
    // funnel'er igennem -> begge recovery-stier ser POST-scroll-skaermen (loeser v0.9.15-stale-cache-bug uden
    // et permanent abonnement). Steady-state (ingen ops, fx 24/7 i et Discord-moede) forbliver SMAL -> intet
    // content-event-bombardement fra Discords video-UI -> ingen 40% husk-CPU / Discord-hak. Debounced.
    void keepCacheFresh() {
        if (mainHandler == null) return;
        wideUntilMs = android.os.SystemClock.uptimeMillis() + 5000;
        applyEventTypes(EVENTS_WIDE);
        mainHandler.removeCallbacks(narrowTask);
        mainHandler.postDelayed(narrowTask, 5000);
    }
    private void applyEventTypes(int types) {
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info == null || info.eventTypes == types) return;
            info.eventTypes = types;
            setServiceInfo(info);
        } catch (Throwable t) { Log.w(TAG, "applyEventTypes", t); }
    }

    // ---------------- WD-recovery (port af meeting-camera/wd-up.sh, in-process) ----------------
    //
    // Taender "Traadloes fejlfinding" via Settings-UI (det ENESTE der virker uden root paa denne
    // Samsung A12 - et globalt adb_wifi_enabled=1-skriv taender IKKE listeneren, se wd-keepalive-
    // spike) og laeser den nye ip:port direkte fra skaermen. Returnerer "ip:port" eller null.
    // Koeres paa en arbejder-traad (IKKE main) - de enkelte node-ops broer selv til main via onMain.
    // Display 0 = telefonskaermen; kraever vaaken skaerm (stay_on_while_plugged_in=7).
    // Aktiver Udviklerindstillinger automatisk (a11y-drevet "tap Build-nummer 7x"), ligesom WD-recovery
    // driver Settings-UI'et. Springer over hvis allerede aktiveret. Samsung One UI nester Build-nummer
    // under "Software information". Kraever enheden en lock-credential (PIN/moenster/kode) efter tap'ene,
    // kan a11y ikke indtaste den -> afbryder + logger (det ene trin er saa engangs-manuelt).
    // probeOnly=true: navigér + rapportér om Build-nummer-raekken findes UDEN at taste (sikkert naar Dev
    // Options allerede er paa). Returnerer true hvis Dev Options er (blevet) aktiveret / fundet ved probe.
    boolean ensureDeveloperOptions(boolean probeOnly) {
        final int d = 0;
        if (!probeOnly) {
            try {
                if (Settings.Global.getInt(getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1) {
                    Log.i(TAG, "dev-options: allerede aktiveret"); return true;
                }
            } catch (Throwable t) { }
        }
        String pf = settingsPreflight();
        if (pf != null) { Log.w(TAG, "dev-options: aborting - " + pf); return false; }
        String prevFilter = windowPkgFilter;
        windowPkgFilter = SETTINGS_PKG;
        try { return ensureDeveloperOptionsInner(probeOnly, d); }
        finally { windowPkgFilter = prevFilter; }
    }

    private boolean ensureDeveloperOptionsInner(boolean probeOnly, final int d) {
        final String bn = "build.?number|byggenummer|build.?nummer|versionsnummer";
        Log.i(TAG, "dev-options: aabner Om telefonen");
        launchD(d, "android.settings.DEVICE_INFO_SETTINGS");
        sleep(2000);
        if (!awaitSettingsWindow(d)) { Log.w(TAG, "dev-options: Settings not in front"); return false; }
        // Samsung: Build-nummer ligger under "Software information". Gaa derind hvis raekken findes.
        for (int i = 0; i < 6; i++) {
            if ("1".equals(stateD(d, bn))) break;
            if ("1".equals(stateD(d, "software information|softwareoplysninger"))) {
                clickD(d, "software information|softwareoplysninger"); sleep(1500); break;
            }
            scrollD(d); sleep(700);
        }
        boolean found = false;
        for (int i = 0; i < 8; i++) {
            if ("1".equals(stateD(d, bn))) { found = true; break; }
            scrollD(d); sleep(700);
        }
        if (!found) { Log.w(TAG, "dev-options: fandt ikke Build-nummer-raekken"); return false; }
        if (probeOnly) { Log.i(TAG, "dev-options: probe OK - Build-nummer fundet"); return true; }
        Log.i(TAG, "dev-options: tapper Build-nummer (op til 8x)");
        final String pin = "enter.*pin|indtast.*pin|enter.*pattern|tegn.*m.nster|enter.*password|indtast.*adgangskode|confirm.*pin|bekr.ft.*pin";
        for (int i = 0; i < 8; i++) {
            clickD(d, bn);
            sleep(800);
            if ("1".equals(stateD(d, pin))) {
                Log.w(TAG, "dev-options: enheden kraever lock-credential - kan ikke automatiseres (engangs-manuel)");
                return false;
            }
            try { if (Settings.Global.getInt(getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1) break; } catch (Throwable t) { }
        }
        boolean ok;
        try { ok = Settings.Global.getInt(getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1; }
        catch (Throwable t) { ok = false; }
        Log.i(TAG, "dev-options: " + (ok ? "aktiveret" : "ikke aktiveret"));
        return ok;
    }

    // synchronized: /wd (ControlServer) OG AdbForward kan begge kalde -> uden laas koerte to recovery-floer
    // samtidig og klikkede checkboxen to gange (TIL->FRA). Serialiseret saa kun ÉN driver Settings ad gangen.
    synchronized String recoverWirelessDebugging() {
        String pf = settingsPreflight();
        if (pf != null) { Log.w(TAG, "wd-recovery: aborting - " + pf); return cachedOrNull(); }
        ensureDeveloperOptions(false);   // automatisk 7-tap hvis Dev Options ikke er paa (ellers no-op)
        windowPkgFilter = SETTINGS_PKG;
        try { return recoverWirelessDebuggingInner(); }
        finally { windowPkgFilter = null; }
    }

    private String recoverWirelessDebuggingInner() {
        final int d = 0;
        final Pattern ipPort = Pattern.compile("[0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+:[0-9]+");

        Log.i(TAG, "wd-recovery: aabner udviklingsindstillinger");
        launchD(d, "android.settings.APPLICATION_DEVELOPMENT_SETTINGS");
        sleep(2000);
        if (!awaitSettingsWindow(d)) { Log.w(TAG, "wd-recovery: Settings not in front"); return cachedOrNull(); }

        // Scroll til "Wireless debugging"-raekken. ^-anker undgaar statusbar-notifikationen.
        boolean found = false;
        for (int i = 0; i < 12; i++) {
            if ("1".equals(stateD(d, "^wireless debugging|^tr.dl.s fejlfinding"))) { found = true; break; }
            scrollD(d);
            sleep(1000);
        }
        if (!found) { Log.w(TAG, "wd-recovery: fandt ikke WD-raekken"); return cachedOrNull(); }
        clickD(d, "^wireless debugging|^tr.dl.s fejlfinding");
        sleep(2000);

        // Kan vi laese en ip:port? HAERDET: en reboot/port-skift kan efterlade en STALE port paa WD-skaermen
        // der ikke lytter (adb connect fejler tavst - set 2026-06-25). Verificér derfor at porten faktisk er
        // LIVE; er den det, er WD oppe og vi er faerdige. Er den IKKE live, slukker vi WD for at tvinge en frisk.
        String ipp = readIpPort(d, ipPort);
        if (ipp != null && portLive(ipp)) { Log.i(TAG, "wd-recovery: allerede TIL + live " + ipp); return remember(ipp); }
        if (ipp != null) {
            Log.w(TAG, "wd-recovery: WD viser stale/doed port " + ipp + " -> slukker for frisk port");
            clickD(d, "use wireless debugging|brug tr.dl.s fejlfinding");   // sluk
            sleep(3000);
        }

        // WD er nu FRA (fra start eller lige slukket) -> taend igen.
        Log.i(TAG, "wd-recovery: taender toggle");
        clickD(d, "use wireless debugging|brug tr.dl.s fejlfinding");
        sleep(3000);

        // Bekraeft "Allow ...?"-dialogen. Match knappen PRAECIST (^allow$/^tillad$) - et bredt
        // 'allow' rammer ellers dialog-TITLEN. Husk valget via checkboxen.
        if ("1".equals(stateD(d, "allow wireless debugging|tillad tr.dl.s fejlfinding"))) {
            // "Always allow on this network" (da: "...på dette netværk") IDEMPOTENT: klik KUN hvis bekraeftet FRA.
            // Foer: et blindt klik slukkede en default-TIL box (og to samtidige recovery-kald klikkede to gange =
            // TIL->FRA) -> WD-valget blev IKKE husket efter reboot. "1"/"?"/"NONE" -> roer den ikke.
            if ("0".equals(isCheckedD(d, "always allow on this network|altid.*netv.rk"))) {
                clickD(d, "always allow on this network|altid.*netv.rk");
                sleep(1000);
            }
            clickD(d, "^allow$|^tillad$");
            sleep(3000);
        }
        // Vent paa en ip:port der ER live (ikke bare laesbar): en frisk toggle kan vise porten et oejeblik
        // foer WD-daemonen reelt lytter.
        ipp = null;
        for (int i = 0; i < 12; i++) {
            String r = readIpPort(d, ipPort);
            if (r != null && portLive(r)) { ipp = r; break; }
            sleep(1000);
        }
        if (ipp == null) { Log.w(TAG, "wd-recovery: ingen LIVE ip:port efter toggle"); return cachedOrNull(); }
        Log.i(TAG, "wd-recovery: laeste live-port " + ipp);
        return remember(ipp);
    }

    // Tjek om en WD ip:port faktisk LYTTER (= live). En reboot/port-skift kan efterlade en stale port paa
    // WD-skaermen der ikke accepterer forbindelser -> adb connect fejler tavst (set 2026-06-25: skaermen viste
    // 40049, men intet lyttede der). Raa TCP-connect til loopback er nok som liveness-tjek (WD lytter paa
    // 127.0.0.1 naar den er live; WD's TLS-handshake behoeves ikke). To korte forsoeg (frisk toggle kan vaere
    // et oejeblik om at begynde at lytte).
    private boolean portLive(String ipp) {
        if (ipp == null) return false;
        int c = ipp.lastIndexOf(':');
        if (c < 0) return false;
        final int port;
        try { port = Integer.parseInt(ipp.substring(c + 1).trim()); } catch (Throwable t) { return false; }
        for (int attempt = 0; attempt < 2; attempt++) {
            Socket s = new Socket();
            try {
                s.connect(new java.net.InetSocketAddress("127.0.0.1", port), 1500);
                return true;
            } catch (Throwable t) {
                // ikke live (endnu)
            } finally {
                try { s.close(); } catch (Throwable ignored) {}
            }
            sleep(400);
        }
        return false;
    }

    // WD-parring for en NY adb-host (fx en frisk PC): aabn "Pair device with pairing code"-dialogen
    // og laes parrings-adresse (ip:port) + 6-cifret kode fra skaermen. Returnerer "ip:port kode" eller
    // null. Bruges af companion-install (engangs pr. PC) saa scrcpy-broen kan tilgaaes Termux-uafhaengigt.
    // Android 12's Wireless Debugging er TLS -> en ny host SKAL parres foer 'adb connect' virker.
    synchronized String startWdPairing() {   // serialiseret med recoverWirelessDebugging (samme Settings-UI)
        String pf = settingsPreflight();
        if (pf != null) { Log.w(TAG, "wd-pair: aborting - " + pf); return null; }
        windowPkgFilter = SETTINGS_PKG;
        try { return startWdPairingInner(); }
        finally { windowPkgFilter = null; }
    }

    private String startWdPairingInner() {
        final int d = 0;
        launchD(d, "android.settings.APPLICATION_DEVELOPMENT_SETTINGS");
        sleep(2000);
        if (!awaitSettingsWindow(d)) { Log.w(TAG, "wd-pair: Settings not in front"); return null; }
        boolean found = false;
        for (int i = 0; i < 12; i++) {
            if ("1".equals(stateD(d, "^wireless debugging|^tr.dl.s fejlfinding"))) { found = true; break; }
            scrollD(d);
            sleep(1000);
        }
        if (!found) { Log.w(TAG, "wd-pair: fandt ikke WD-raekken"); return null; }
        clickD(d, "^wireless debugging|^tr.dl.s fejlfinding");
        sleep(2000);

        // Aabn parrings-dialogen (scroll lidt hvis raekken ikke ses).
        for (int i = 0; i < 5; i++) {
            if ("1".equals(stateD(d, "pair device with pairing code|pairing code|parringskode"))) break;
            scrollD(d);
            sleep(800);
        }
        clickD(d, "pair device with pairing code|parring af enhed med parringskode|pairing code");
        sleep(2500);

        // Laes kode (et tekst-node der ER praecis 6 cifre) + parrings-adresse (ip:port).
        String code = gettextD(d, "^[0-9]{6}$");
        String addr = gettextD(d, "[0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+:[0-9]+");
        if (code == null || code.equals("NONE") || addr == null || addr.equals("NONE")) {
            Log.w(TAG, "wd-pair: kunne ikke laese kode/adresse");
            return null;
        }
        Log.i(TAG, "wd-pair: dialog aaben, adresse " + addr);
        return addr + " " + code;
    }

    private String readIpPort(int d, Pattern ipPort) {
        String t = gettextD(d, ipPort.pattern());
        if (t == null || t.equals("NONE")) return null;
        Matcher m = ipPort.matcher(t);
        return m.find() ? m.group() : null;
    }

    private String remember(String ipp) { Rig.lastWdIpPort = ipp; return ipp; }
    private String cachedOrNull() { return Rig.lastWdIpPort.isEmpty() ? null : Rig.lastWdIpPort; }
    private void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignored) {} }

    // ---------------- DeX-reconnect (port af meeting-camera/lib.sh::ensure_dex_up, adb-frit) ----------------
    //
    // Sikr at Samsung DeX (display 2) er oppe. Kaldes paa boot/recovery naar Rig.dexReconnect=true.
    // Quick-settings aabnes via performGlobalAction (a11y) i stedet for adb 'cmd statusbar'. Returnerer
    // true hvis DeX er oppe. Bemaerk: skaerm-wake forudsaetter stay-awake-while-charging (display 0
    // taendt); a11y kan ikke selv taende en slukket skaerm. Returnerer hurtigt hvis DeX allerede er oppe.
    boolean ensureDexUp() {
        final int dex = 2;
        if ("1".equals(stateD(dex, "."))) return true;   // DeX-displayet har allerede noder -> oppe
        Log.i(TAG, "dex-up: DeX nede - forsoeger at taende via quick-settings");
        if (Build.VERSION.SDK_INT >= 31) {
            onMain(new Job() { public String run() { performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS); return "OK"; } }, 3000);
        }
        sleep(1500);
        clickD(0, "^dex,|samsung dex");          // DeX-tile (desc fx "DeX, Off., Button")
        sleep(2000);
        if ("1".equals(stateD(0, "samsung dex|start dex"))) {   // evt. valg-popup
            clickD(0, "samsung dex|start dex");
            sleep(2000);
        }
        onMain(new Job() { public String run() { performGlobalAction(GLOBAL_ACTION_BACK); return "OK"; } }, 2000);
        for (int i = 0; i < 12; i++) { if ("1".equals(stateD(dex, "."))) break; sleep(2000); }
        boolean up = "1".equals(stateD(dex, "."));
        Log.i(TAG, "dex-up: DeX " + (up ? "oppe" : "kom IKKE op"));
        return up;
    }

    // ---------------- RPC-ops (port af DexRPC's TapService, samme semantik/svar) ----------------

    private String listDisplays() {
        DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        Display[] ds = dm.getDisplays();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ds.length; i++) {
            if (sb.length() > 0) sb.append(",");
            sb.append(ds[i].getDisplayId()).append(":").append(ds[i].getRotation());
        }
        return sb.toString();
    }

    private String rotationOf(int d) {
        DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        Display disp = dm.getDisplay(d);
        if (disp == null) return "ERR no-display";
        return String.valueOf(disp.getRotation());
    }

    private String doScrollRpc(int displayId, boolean back) {
        AccessibilityNodeInfo s = findScrollable(displayId);
        if (s == null) return "NONE no-scrollable";
        int action = back ? AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                          : AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
        boolean ok = s.performAction(action);
        return ok ? "OK scroll" : "ERR scroll-false";
    }

    private String doGlobal(String name) {
        int a;
        if (name.equals("back")) a = GLOBAL_ACTION_BACK;
        else if (name.equals("home")) a = GLOBAL_ACTION_HOME;
        else if (name.equals("recents")) a = GLOBAL_ACTION_RECENTS;
        else if (name.equals("notifications")) a = GLOBAL_ACTION_NOTIFICATIONS;
        else if (name.equals("quicksettings")) a = GLOBAL_ACTION_QUICK_SETTINGS;
        else return "ERR unknown-action";
        boolean ok = performGlobalAction(a);
        return ok ? "OK" : "ERR false";
    }

    // Tastatur-input: skriv tekst i det INPUT-fokuserede felt via ACTION_SET_TEXT (a11y kan ikke injicere raa
    // key-events; set_text er den robuste vej). Browser-siden sender hele feltets oenskede indhold ved hver
    // taste-aendring, saa feltet spejler det man skriver. Newlines fjernes (linje-protokollen 8127 er linjebaseret).
    private String doSetText(String s) {
        AccessibilityNodeInfo n = inputFocus();
        if (n == null) return "NONE no-focus";
        s = s.replace("\n", " ").replace("\r", " ");
        Bundle b = new Bundle();
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, s);
        boolean ok = n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
        return ok ? "OK" : "ERR set-text-false";
    }

    // Enter/IME-handling (send/soeg/go) paa det fokuserede felt. ACTION_IME_ENTER kraever API 30+.
    private String doImeEnter() {
        AccessibilityNodeInfo n = inputFocus();
        if (n == null) return "NONE no-focus";
        if (Build.VERSION.SDK_INT >= 30) {
            boolean ok = n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
            return ok ? "OK" : "ERR ime-false";
        }
        return "ERR ime-needs-api30";
    }

    private AccessibilityNodeInfo inputFocus() {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            return root != null ? root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) : null;
        } catch (Throwable t) { return null; }
    }

    private String doLaunch(int d, String action, String data, String pkg) {
        try {
            Intent intent = new Intent(action);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (data != null && !data.equals("-")) intent.setData(Uri.parse(data));
            if (pkg != null && !pkg.equals("-")) intent.setPackage(pkg);
            ActivityOptions opts = ActivityOptions.makeBasic();
            opts.setLaunchDisplayId(d);
            startActivity(intent, opts.toBundle());
            return "OK launched";
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    private String dumpDisplay(int displayId) {
        List<AccessibilityWindowInfo> wins = windowsForDisplay(displayId);
        if (wins == null) return "NONE (no windows on display " + displayId + ")";
        StringBuilder sb = new StringBuilder();
        int[] count = new int[]{0};
        for (int i = 0; i < wins.size(); i++) {
            AccessibilityWindowInfo w = wins.get(i);
            if (w == null) continue;
            AccessibilityNodeInfo root = w.getRoot();
            if (root == null) continue;
            dumpNode(root, sb, count);
        }
        if (sb.length() == 0) return "NONE (empty)";
        return sb.toString().trim();
    }

    private void dumpNode(AccessibilityNodeInfo n, StringBuilder sb, int[] count) {
        if (n == null || count[0] > 400) return;
        CharSequence t = n.getText();
        CharSequence d = n.getContentDescription();
        boolean interesting = (t != null && t.length() > 0) || (d != null && d.length() > 0) || n.isClickable();
        if (interesting) {
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            sb.append("[").append(n.getClassName()).append("] ")
              .append("t='").append(t == null ? "" : t).append("' ")
              .append("d='").append(d == null ? "" : d).append("' ")
              .append(r.left).append(",").append(r.top).append(",").append(r.right).append(",").append(r.bottom)
              .append(n.isClickable() ? " CLICK" : "")
              .append("\n");
            count[0]++;
        }
        int cc = n.getChildCount();
        for (int i = 0; i < cc; i++) dumpNode(n.getChild(i), sb, count);
    }

    private String doGesture(final int x, final int y, final int x2, final int y2, final int displayId, final int dur) {
        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] completed = new boolean[]{false};
        final boolean[] dispatched = new boolean[]{true};
        mainHandler.post(new Runnable() {
            public void run() {
                Path p = new Path();
                p.moveTo(x, y);
                if (x2 >= 0 && y2 >= 0) p.lineTo(x2, y2);
                GestureDescription.StrokeDescription stroke =
                        new GestureDescription.StrokeDescription(p, 0L, (long) dur);
                GestureDescription.Builder b = new GestureDescription.Builder();
                b.addStroke(stroke);
                if (Build.VERSION.SDK_INT >= 30) {
                    try { b.setDisplayId(displayId); } catch (Throwable t) { Log.e(TAG, "setDisplayId", t); }
                }
                boolean ok = dispatchGesture(b.build(), new GestureResultCallback() {
                    @Override public void onCompleted(GestureDescription g) { completed[0] = true; latch.countDown(); }
                    @Override public void onCancelled(GestureDescription g) { completed[0] = false; latch.countDown(); }
                }, null);
                if (!ok) { dispatched[0] = false; latch.countDown(); }
            }
        });
        try { latch.await(5000, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { return "ERR interrupted"; }
        if (!dispatched[0]) return "ERR dispatch-false";
        return completed[0] ? "OK" : "ERR cancelled";
    }

    // ---------------- node-helpers (uaendret fra DexRPC's logik) ----------------

    // Vinduer for et display. API 30+: alle displays (multi-display/DeX). <30: kun det aktive
    // (default) display via getWindows() - aeldre Android (8-10) har ikke getWindowsOnAllDisplays,
    // saa multi-display/DeX falder gracefuldt bort og appen virker enkelt-display.
    private List<AccessibilityWindowInfo> rawWindowsForDisplay(int d) {
        if (Build.VERSION.SDK_INT >= 30) {
            SparseArray<List<AccessibilityWindowInfo>> all = getWindowsOnAllDisplays();
            return all == null ? null : all.get(d);
        }
        if (d == Display.DEFAULT_DISPLAY) return getWindows();
        return null;
    }

    // All node/scroll lookups go through here. While windowPkgFilter is set (Settings-driving
    // routines), only windows of that package are visible to findNode/findScrollable/matchText,
    // so a stray overlay, notification shade or foreground app can never be scrolled or tapped.
    private List<AccessibilityWindowInfo> windowsForDisplay(int d) {
        List<AccessibilityWindowInfo> wins = rawWindowsForDisplay(d);
        String pkg = windowPkgFilter;
        if (wins == null || pkg == null) return wins;
        List<AccessibilityWindowInfo> out = new java.util.ArrayList<AccessibilityWindowInfo>();
        for (int i = 0; i < wins.size(); i++) {
            AccessibilityWindowInfo w = wins.get(i);
            if (w == null) continue;
            AccessibilityNodeInfo root = w.getRoot();
            if (root == null) continue;
            CharSequence p = root.getPackageName();
            if (p != null && pkg.contentEquals(p)) out.add(w);
        }
        return out;
    }

    private String matchText(int d, Pattern pat) {
        List<AccessibilityWindowInfo> wins = windowsForDisplay(d);
        if (wins == null) return "NONE";
        for (int i = 0; i < wins.size(); i++) {
            AccessibilityWindowInfo w = wins.get(i);
            if (w == null) continue;
            AccessibilityNodeInfo root = w.getRoot();
            if (root == null) continue;
            String r = dfsText(root, pat);
            if (r != null) return r;
        }
        return "NONE";
    }

    // MAX_DFS_DEPTH: haard rekursions-graense. Reelle UI-traeer er < ~30 dybe; en graense paa 100 fanger et
    // patologisk/cyklisk traee UDEN at kunne StackOverflow'e (som ellers kun fanges grimt af onMain's catch).
    private static final int MAX_DFS_DEPTH = 100;

    private String dfsText(AccessibilityNodeInfo n, Pattern pat) { return dfsText(n, pat, 0); }
    private String dfsText(AccessibilityNodeInfo n, Pattern pat, int depth) {
        if (n == null || depth > MAX_DFS_DEPTH) return null;
        CharSequence t = n.getText();
        CharSequence d = n.getContentDescription();
        if (t != null && pat.matcher(t).find()) return t.toString();
        if (d != null && pat.matcher(d).find()) return d.toString();
        int cc = n.getChildCount();
        for (int i = 0; i < cc; i++) {
            String r = dfsText(n.getChild(i), pat, depth + 1);
            if (r != null) return r;
        }
        return null;
    }

    private AccessibilityNodeInfo findNode(int displayId, Pattern pat) {
        List<AccessibilityWindowInfo> wins = windowsForDisplay(displayId);
        if (wins == null) return null;
        for (int i = 0; i < wins.size(); i++) {
            AccessibilityWindowInfo w = wins.get(i);
            if (w == null) continue;
            AccessibilityNodeInfo root = w.getRoot();
            if (root == null) continue;
            AccessibilityNodeInfo found = dfs(root, pat);
            if (found != null) return found;
        }
        return null;
    }

    private AccessibilityNodeInfo dfs(AccessibilityNodeInfo n, Pattern pat) { return dfs(n, pat, 0); }
    private AccessibilityNodeInfo dfs(AccessibilityNodeInfo n, Pattern pat, int depth) {
        if (n == null || depth > MAX_DFS_DEPTH) return null;
        CharSequence t = n.getText();
        CharSequence d = n.getContentDescription();
        if ((t != null && pat.matcher(t).find()) || (d != null && pat.matcher(d).find())) return n;
        int cc = n.getChildCount();
        for (int i = 0; i < cc; i++) {
            AccessibilityNodeInfo r = dfs(n.getChild(i), pat, depth + 1);
            if (r != null) return r;
        }
        return null;
    }

    private String performClick(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo t = n;
        int guard = 0;
        while (t != null && !t.isClickable() && guard < 25) { t = t.getParent(); guard++; }
        AccessibilityNodeInfo target = (t != null) ? t : n;
        boolean ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        return ok ? "OK click" : "ERR click-false";
    }

    private AccessibilityNodeInfo findScrollable(int displayId) {
        List<AccessibilityWindowInfo> wins = windowsForDisplay(displayId);
        if (wins == null) return null;
        for (int i = 0; i < wins.size(); i++) {
            AccessibilityWindowInfo w = wins.get(i);
            if (w == null) continue;
            AccessibilityNodeInfo root = w.getRoot();
            if (root == null) continue;
            AccessibilityNodeInfo s = dfsScroll(root);
            if (s != null) return s;
        }
        return null;
    }

    // Innermost scrollable wins. Stock Android 13+ Settings wraps each screen in an outer ScrollView
    // whose only job is to collapse the toolbar; the real list (RecyclerView) is nested inside it.
    // Returning the outer one meant "scroll" collapsed the toolbar and the list never moved, so
    // rows below the fold (e.g. Wireless debugging) were never found. Seen on Moto G 5G (2022).
    private AccessibilityNodeInfo dfsScroll(AccessibilityNodeInfo n) {
        if (n == null) return null;
        int cc = n.getChildCount();
        for (int i = 0; i < cc; i++) {
            AccessibilityNodeInfo r = dfsScroll(n.getChild(i));
            if (r != null) return r;
        }
        return n.isScrollable() ? n : null;
    }
}
