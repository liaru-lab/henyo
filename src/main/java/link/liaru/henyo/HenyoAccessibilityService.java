package link.liaru.henyo;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.Region;
import android.hardware.HardwareBuffer;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import android.net.Uri;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.util.DisplayMetrics;
import android.util.SparseArray;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

public class HenyoAccessibilityService extends AccessibilityService {
    private static final int PROTOCOL_VERSION = 1;
    private static final String CONTRACT_REVISION = "remote-control.core/1.0.0";
    private static final String CAPABILITY_PROFILE = "remote-control.core/1";
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Pattern PHONE = Pattern.compile("\\+?[0-9][0-9 .()_-]{7,}[0-9]");
    private static final int ENDPOINT_LIMITED_HEALTH = 1;
    private static final int ENDPOINT_LOCAL_ONLY_MANAGEMENT = 2;
    private static final int ENDPOINT_REMOTE_PAIRING = 3;
    private static final int ENDPOINT_AUTHENTICATED_CONTROL = 4;
    private static final int ENDPOINT_TOKEN_MANAGEMENT = 5;
    private static final int ENDPOINT_LOCAL_LEGACY = 6;
    private static final int ENDPOINT_UNKNOWN = 7;
    private static final int ENDPOINT_PAIRING_STATUS = 8;
    private static final long ACTION_TREE_INITIAL_DELAY_MS = 200L;
    private static final long ACTION_TREE_MAX_DELAY_MS = 1000L;
    private static final long ACTION_TREE_SETTLE_WINDOW_MS = 10_000L;
    private static final long ACTION_TREE_QUIET_WINDOW_MS = 400L;
    private static final int ACTION_TREE_MATCHING_DIGESTS = 2;
    private static final long MAJOR_TREE_DEBOUNCE_MS = 200L;
    private static final int UI_EVENT_NOISE = 0;
    private static final int UI_EVENT_RELEVANT = 1;
    private static final int UI_EVENT_MAJOR = 2;
    private static final int CAPTURE_MAPPING_LIMIT = 16;
    private static final long CAPTURE_MAPPING_TTL_MS = 120_000L;
    private static volatile HenyoAccessibilityService instance;

    private final Object serverLock = new Object();
    private final Object uiTreeStateLock = new Object();
    private final Object wsSessionsLock = new Object();
    private final Object uiTreeScheduleLock = new Object();
    private final Object clientSocketsLock = new Object();
    private final Object controlExecutionLock = new Object();
    private final Object captureMappingsLock = new Object();
    private final ThreadLocal<String> requestBearerToken = new ThreadLocal<>();
    private final ThreadLocal<String> requestTargetContextId = new ThreadLocal<>();
    private final ThreadLocal<Long> requestControlTicket = new ThreadLocal<>();
    private final ThreadLocal<WsSession> requestWsSession = new ThreadLocal<>();
    private final ThreadLocal<OperationDeadline> requestDeadline = new ThreadLocal<>();
    private final ThreadLocal<Runnable> requestVisualCue = new ThreadLocal<>();
    private final ThreadLocal<ConditionalWorkflow.Target> requestWorkflowTarget = new ThreadLocal<>();
    private final ThreadLocal<String> requestTaskId = new ThreadLocal<>();
    private final ThreadLocal<Long> requestAssistanceEpoch = new ThreadLocal<>();
    private final TaskLifecycle taskLifecycle = new TaskLifecycle();
    private final ThreadLocal<Boolean> requestSensitiveGrant = ThreadLocal.withInitial(() -> false);
    private final ThreadLocal<Boolean> requestMutationAccepted = ThreadLocal.withInitial(() -> false);
    private ControlOwnership controlOwnership;
    private final PerformanceMetrics performanceMetrics = new PerformanceMetrics();
    private final LinkedHashMap<String, CaptureCoordinateMapping> captureMappings = new LinkedHashMap<>();
    private final TargetHistoryStore targetHistoryStore = new TargetHistoryStore();
    private final WindowRootFailureCache windowRootFailureCache = new WindowRootFailureCache();
    private final ScheduledExecutorService uiTreeExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "henyo-ui-tree");
        thread.setDaemon(true);
        return thread;
    });
    private final ThreadPoolExecutor clientExecutor = new ThreadPoolExecutor(
            2, 16, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(), r -> {
                Thread thread = new Thread(r, "henyo-client");
                thread.setDaemon(true);
                return thread;
            });
    private final ThreadPoolExecutor windowRootExecutor = new ThreadPoolExecutor(
            0, 8, 30L, TimeUnit.SECONDS, new SynchronousQueue<>(), r -> {
                Thread thread = new Thread(r, "henyo-window-root");
                thread.setDaemon(true);
                return thread;
            });
    private final ThreadPoolExecutor screenshotExecutor = new ThreadPoolExecutor(
            2, 2, 30L, TimeUnit.SECONDS, new java.util.concurrent.ArrayBlockingQueue<>(16), r -> {
                Thread thread = new Thread(r, "henyo-screenshot");
                thread.setDaemon(true);
                return thread;
            });
    private volatile boolean running;
    private volatile long lastEventTime;
    private ServerSocket serverSocket;
    private Thread serverThread;
    private volatile String activeBindHost = RemoteAccessConfig.DEFAULT_BIND_HOST;
    private volatile int activeBindPort = RemoteAccessConfig.DEFAULT_PORT;
    private volatile boolean activeRemoteServing;
    private volatile int activeWsSessions;
    private long uiEventSeq;
    private volatile long lastRelevantUiEventAt;
    private volatile long lastMajorUiEventAt;
    private volatile String lastObservedPackageName = "";
    private volatile String lastObservedClassName = "";
    private volatile int preferredTargetWindowId = -1;
    private volatile int preferredTargetDisplayId = Display.DEFAULT_DISPLAY;
    private volatile String lastTargetContextId = "local";
    private long treeVersion;
    private long actionSeq;
    private volatile String serviceEpoch = "";
    private ScheduledFuture<?> pendingMajorTreePush;
    private final List<WsSession> wsSessions = new ArrayList<>();
    private final List<Socket> clientSockets = new ArrayList<>();
    private final Map<Socket, String> authorizedHttpClients = new HashMap<>();
    private BearerTokenManager bearerTokens;
    private AdbWirelessDiscovery adbWirelessDiscovery;
    private ConnectionStatusOverlay connectionStatusOverlay;
    private TailscaleWatchdog tailscaleWatchdog;

    @Override
    protected void onServiceConnected() {
        running = true;
        instance = this;
        D1Runtime.get(this).resume();
        serviceEpoch = UUID.randomUUID().toString();
        synchronized (captureMappingsLock) {
            captureMappings.clear();
        }
        targetHistoryStore.clearAll();
        windowRootFailureCache.clearAll();
        bearerTokens = new BearerTokenManager(this);
        controlOwnership = new ControlOwnership(getSharedPreferences("control", MODE_PRIVATE)
                .getBoolean("stopped", false));
        adbWirelessDiscovery = new AdbWirelessDiscovery(this);
        connectionStatusOverlay = new ConnectionStatusOverlay(this, performanceMetrics);
        connectionStatusOverlay.setControlActions(() -> setControlStopped(this, true),
                () -> setControlStopped(this, false));
        updateControlPresentation();
        tailscaleWatchdog = new TailscaleWatchdog(this);
        tailscaleWatchdog.start();
        startHttpServer();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        long callbackStartedNanos = System.nanoTime();
        lastEventTime = System.currentTimeMillis();
        String eventPackage = str(event.getPackageName());
        if (!eventPackage.isEmpty() && !ExcludedAppStore.load(this).contains(eventPackage)
                && event.getWindowId() >= 0) {
            preferredTargetWindowId = event.getWindowId();
            if (Build.VERSION.SDK_INT >= 30) preferredTargetDisplayId = event.getDisplayId();
            if (isTargetHistoryEvent(event.getEventType())) {
                recordTargetHint(lastTargetContextId, eventPackage, event.getWindowId(),
                        Build.VERSION.SDK_INT >= 30 ? event.getDisplayId() : Display.DEFAULT_DISPLAY);
            }
        }
        UiEventClassification classification = classifyUiEvent(event);
        if (classification.kind == UI_EVENT_NOISE) {
            performanceMetrics.recordAccessibility(classification.kind, SystemClock.uptimeMillis(),
                    System.nanoTime() - callbackStartedNanos);
            return;
        }
        long now = SystemClock.elapsedRealtime();
        long eventSeq;
        boolean majorChange;
        synchronized (uiTreeStateLock) {
            eventSeq = ++uiEventSeq;
            lastRelevantUiEventAt = now;
            String packageName = classification.packageName;
            String className = classification.className;
            boolean foregroundChanged = !packageName.isEmpty() && !packageName.equals(lastObservedPackageName);
            majorChange = classification.kind == UI_EVENT_MAJOR || foregroundChanged;
            if (!packageName.isEmpty()) {
                lastObservedPackageName = packageName;
            }
            if (!className.isEmpty()) {
                lastObservedClassName = className;
            }
            if (majorChange) {
                lastMajorUiEventAt = now;
            }
        }
        markSessionsUiDirty(eventSeq, now);
        scheduleDirtyUiEvent(eventSeq, now);
        if (majorChange) {
            scheduleMajorUiTreePush();
        }
        performanceMetrics.recordAccessibility(classification.kind, now,
                System.nanoTime() - callbackStartedNanos);
    }

    @Override
    public void onInterrupt() {
    }

    private static boolean isTargetHistoryEvent(int eventType) {
        return eventType == AccessibilityEvent.TYPE_VIEW_CLICKED
                || eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED
                || eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_END;
    }

    @Override
    public void onDestroy() {
        running = false;
        D1Runtime.get(this).suspend();
        ControlActionReceiver.cancel(this);
        if (instance == this) instance = null;
        if (connectionStatusOverlay != null) {
            connectionStatusOverlay.destroy();
            connectionStatusOverlay = null;
        }
        if (tailscaleWatchdog != null) {
            tailscaleWatchdog.stop();
            tailscaleWatchdog = null;
        }
        uiTreeExecutor.shutdownNow();
        closeHttpServer();
        clientExecutor.shutdownNow();
        windowRootExecutor.shutdownNow();
        // Drain callbacks so that hardware buffers are released even at shutdown.
        screenshotExecutor.shutdown();
        super.onDestroy();
    }

    @Override
    protected void dump(java.io.FileDescriptor fd, java.io.PrintWriter writer, String[] args) {
        if(args!=null&&java.util.Arrays.asList(args).contains("--d1"))D1Runtime.get(this).dump(writer);
        else super.dump(fd,writer,args);
    }

    static void setTailscaleWatchdogEnabled(Context context, boolean enabled) {
        TailscaleWatchdog.setEnabled(context, enabled);
        HenyoAccessibilityService service = instance;
        if (service != null && service.tailscaleWatchdog != null) {
            service.tailscaleWatchdog.checkSoon();
        }
    }

    static boolean isControlStopped(Context context) {
        HenyoAccessibilityService service = instance;
        return service == null || service.controlOwnership == null
                ? context.getSharedPreferences("control", MODE_PRIVATE).getBoolean("stopped", false)
                : service.controlOwnership.stopped();
    }

    static ObservationEffectModel.Mode observationMode(Context context) {
        return ObservationEffectModel.Mode.fromValue(context.getSharedPreferences("presentation", MODE_PRIVATE)
                .getString("observation_effect", ObservationEffectModel.Mode.FRAME_GLOW.value));
    }

    static int messageBackgroundOpacity(Context context) {
        return MessagePanelStyle.clamp(context.getSharedPreferences("presentation", MODE_PRIVATE)
                .getInt("message_background_opacity", MessagePanelStyle.DEFAULT_OPACITY));
    }

    static void setMessageBackgroundOpacity(Context context, int value) {
        int percent = MessagePanelStyle.clamp(value);
        context.getSharedPreferences("presentation", MODE_PRIVATE).edit()
                .putInt("message_background_opacity", percent).apply();
        HenyoAccessibilityService service = instance;
        if (service != null && service.connectionStatusOverlay != null)
            service.connectionStatusOverlay.setMessageBackgroundOpacity(percent);
    }

    static void setObservationMode(Context context, ObservationEffectModel.Mode mode) {
        context.getSharedPreferences("presentation", MODE_PRIVATE).edit()
                .putString("observation_effect", mode.value).apply();
        HenyoAccessibilityService service = instance;
        if (service != null && service.connectionStatusOverlay != null)
            service.connectionStatusOverlay.setObservationMode(mode);
    }

    static String controlState(Context context) {
        HenyoAccessibilityService service = instance;
        return service == null || service.controlOwnership == null
                ? (isControlStopped(context) ? "stopped" : "available") : service.controlOwnership.state();
    }

    static void setControlStopped(Context context, boolean stopped) {
        HenyoAccessibilityService service = instance;
        if (service != null && service.controlOwnership != null) {
            synchronized (service.controlOwnership) {
                if (stopped) service.controlOwnership.stop();
                else service.controlOwnership.resume();
                service.taskLifecycle.invalidate(null);
            }
        }
        context.getSharedPreferences("control", MODE_PRIVATE).edit().putBoolean("stopped", stopped).apply();
        if(stopped) D1Runtime.get(context).suspend();
        if (service != null) service.updateControlPresentation();
    }

    private void updateControlPresentation() {
        boolean stopped = controlOwnership.stopped();
        if (connectionStatusOverlay != null) {
            connectionStatusOverlay.setControlStopped(stopped);
            if (stopped) connectionStatusOverlay.setConnected(false);
            else refreshConnectionStatusOverlay();
        }
        ControlActionReceiver.updateNotification(this, stopped);
    }

    private void checkRequestSession() {
        WsSession session = requestWsSession.get();
        if (session != null && (session.closed || !session.authenticated))
            throw new ControlOwnership.Unavailable("control_stopped");
    }

    private void checkControl() {
        checkRequestSession();
        checkDeadline();
        Long ticket = requestControlTicket.get();
        if (ticket == null) throw new ControlOwnership.Unavailable("control_stopped");
        String token = requestBearerToken.get();
        requireScope(token, BearerTokenManager.SCOPE_CONTROL, "control_permission_required");
        boolean wasAvailable = controlOwnership.owner().isEmpty();
        synchronized (controlOwnership) {
            String taskId = requestTaskId.get();
            if (taskId == null || taskId.isEmpty()) taskId = "legacy:" + currentTargetContextId();
            if (taskLifecycle.completed(currentTargetContextId(), taskId))
                throw new OperationFailure("stale_task", 409, "not_applied");
            controlOwnership.check(ticket, currentTargetContextId());
            taskLifecycle.start(currentTargetContextId(), taskId);
        }
        if (wasAvailable) ControlActionReceiver.updateNotification(this, controlOwnership.stopped());
    }

    private void checkDeadline() {
        checkRequestSession();
        OperationDeadline deadline = requestDeadline.get();
        if (deadline != null && deadline.expired(System.nanoTime()))
            throw new OperationFailure("deadline_exceeded", 408, "not_applied");
    }

    private static String taskIdFor(Map<String, String> envelope) {
        if (!envelope.containsKey("taskId")) return "";
        String id = envelope.get("taskId");
        if (!TaskLifecycle.validId(id)) throw new OperationFailure("task_id_invalid", 400, "not_applied");
        return id;
    }

    private TaskLifecycle.Token finishCurrentTask() {
        String owner = currentTargetContextId();
        String id = requestTaskId.get();
        if (id == null || id.isEmpty()) throw new OperationFailure("task_id_required", 400, "not_applied");
        synchronized (controlOwnership) {
            checkDeadline();
            Long ticket = requestControlTicket.get();
            if (ticket == null || !controlOwnership.isCurrent(ticket, owner))
                throw new ControlOwnership.Unavailable(controlOwnership.stopped()
                        || ticket == null || ticket != controlOwnership.ticket() ? "control_stopped" : "control_owned");
            if (taskLifecycle.isEmpty()) taskLifecycle.start(owner, id);
            boolean alreadyCompleted = taskLifecycle.completed(owner, id);
            TaskLifecycle.Token completed = taskLifecycle.finish(owner, id);
            if (completed == null) throw new OperationFailure("stale_task", 409, "not_applied");
            if (!alreadyCompleted) controlOwnership.completeTask(owner);
            ControlActionReceiver.updateNotification(this, false);
            return completed;
        }
    }

    private java.util.function.BooleanSupplier presentationGuard(TaskLifecycle.Token task) {
        return () -> taskLifecycle.isCurrent(task) && !controlOwnership.stopped();
    }

    private java.util.function.BooleanSupplier activePresentationGuard() {
        String owner = currentTargetContextId();
        TaskLifecycle.Token task = taskLifecycle.active(owner);
        OperationDeadline deadline = requestDeadline.get();
        Long ticket = requestControlTicket.get();
        return () -> (task == null ? taskLifecycle.isEmpty() : taskLifecycle.isCurrent(task)) && ticket != null
                && controlOwnership.isCurrent(ticket, owner)
                && (deadline == null || !deadline.expired(System.nanoTime()));
    }

    private static OperationDeadline deadlineFor(Map<String, String> envelope, long receivedNanos, long maximumMs) {
        long timeout = maximumMs;
        if (envelope.containsKey("timeoutMs")) {
            try { timeout = Long.parseLong(envelope.get("timeoutMs")); }
            catch (NumberFormatException e) { return null; }
        }
        return timeout < 1 || timeout > maximumMs ? null : new OperationDeadline(receivedNanos, timeout);
    }

    private boolean controlledGlobalAction(int action) {
        return controlledDispatch(() -> performGlobalAction(action));
    }

    private <T> T controlledDispatch(java.util.function.Supplier<T> action) {
        checkControl();
        T dispatched = controlOwnership.dispatch(requestControlTicket.get(), currentTargetContextId(), () -> {
            checkRequestSession();
            checkDeadline();
            Long epoch=requestAssistanceEpoch.get();
            if(epoch!=null) {
                D1Runtime runtime=D1Runtime.get(this);
                if(!runtime.enabled())throw new OperationFailure("assistance_disabled",409,"not_applied");
                if(runtime.epoch()!=epoch)throw new OperationFailure("workflow_semantic_changed",409,"not_applied");
            }
            T result;
            try { result = action.get(); }
            catch (RuntimeException e) {
                // A platform/Binder exception cannot prove that submission had no effect.
                requestMutationAccepted.set(true);
                throw e;
            }
            if (Boolean.TRUE.equals(result) || result instanceof ComponentName) requestMutationAccepted.set(true);
            return result;
        });
        if (Boolean.TRUE.equals(dispatched) || dispatched instanceof ComponentName) {
            Runnable cue = requestVisualCue.get(); requestVisualCue.remove();
            if (cue != null) cue.run();
        }
        return dispatched;
    }

    private String failureOutcome(String outcome) {
        return "not_applied".equals(outcome) && requestMutationAccepted.get() ? "unknown" : outcome;
    }

    private Response withFailureOutcome(Response response) {
        if (!"application/json".equals(response.contentType)) return response;
        String body = new String(response.body, StandardCharsets.UTF_8);
        Map<String, String> fields = parseJsonObject(body);
        if (!"false".equals(fields.get("ok")) || !body.endsWith("}")) return response;
        String status = response.status;
        if (status.startsWith("200 ")) status = "409 ERROR";
        String suffix = "";
        String code = fields.getOrDefault("code", fields.getOrDefault("error", "action_rejected"));
        if (!fields.containsKey("code")) suffix += ",\"code\":\""
                + escape(code) + "\"";
        if (!fields.containsKey("error")) suffix += ",\"error\":\"" + escape(code) + "\"";
        if (!fields.containsKey("outcome")) suffix += ",\"outcome\":\"" + failureOutcome("not_applied") + "\"";
        return new Response(status, response.contentType,
                (body.substring(0, body.length() - 1) + suffix + "}").getBytes(StandardCharsets.UTF_8), response.headers);
    }

    private boolean controlledNodeAction(AccessibilityNodeInfo node, int action, Bundle arguments) {
        if (node == null) throw new OperationFailure("stale_target", 409, "not_applied");
        int expectedWindowId = node.getWindowId();
        String expectedPackage = str(node.getPackageName());
        if (expectedPackage.isEmpty() || !node.refresh() || node.getWindowId() != expectedWindowId
                || !expectedPackage.equals(str(node.getPackageName())))
            throw new OperationFailure("stale_target", 409, "not_applied");
        List<AccessibilityWindowInfo> windows = allWindows();
        try {
            for (AccessibilityWindowInfo window : windows) {
                if (window == null || window.getId() != node.getWindowId()) continue;
                AccessibilityNodeInfo root = windowRoot(window);
                if (root == null) throw new OperationFailure("tree_unavailable", 503, "not_applied");
                try {
                    if (root.getWindowId() != expectedWindowId
                            || !expectedPackage.equals(str(root.getPackageName())))
                        throw new OperationFailure("stale_target", 409, "not_applied");
                    requireRootAccess(root);
                    requireWorkflowNodePoint(node, windows, window, root);
                } finally { root.recycle(); }
                return controlledDispatch(() -> node.performAction(action, arguments));
            }
            throw new OperationFailure("stale_target", 409, "not_applied");
        } finally { recycleWindows(windows); }
    }

    private void controlledStartActivity(Intent intent) {
        controlledDispatch(() -> { startActivity(intent); return true; });
    }

    static void clientRevoked(String tokenId) {
        HenyoAccessibilityService service = instance;
        if (service == null) return;
        List<WsSession> revoked = new ArrayList<>();
        synchronized (service.wsSessionsLock) {
            for (WsSession session : service.wsSessions) {
                if (tokenId.equals(session.sessionTokenId)) {
                    session.authenticated = false;
                    revoked.add(session);
                }
            }
        }
        for (WsSession session : revoked) service.unregisterWsSession(session);
        List<Socket> httpClients = new ArrayList<>();
        synchronized (service.clientSocketsLock) {
            for (Map.Entry<Socket, String> entry : service.authorizedHttpClients.entrySet())
                if (tokenId.equals(entry.getValue())) httpClients.add(entry.getKey());
        }
        for (Socket socket : httpClients) closeQuietly(socket);
        service.controlOwnership.release("token:" + tokenId);
        service.targetHistoryStore.clear("token:" + tokenId);
    }

    static RemoteAccessConfig applyRemoteAccessConfig(Context context, RemoteAccessConfig.Update update)
            throws RemoteAccessConfig.ValidationException, IOException {
        HenyoAccessibilityService service = instance;
        if (service == null) {
            return RemoteAccessConfig.save(context, update);
        }
        RemoteAccessConfig current = RemoteAccessConfig.load(context);
        RemoteAccessConfig config = current.with(update);
        service.restartHttpServer(config);
        RemoteAccessConfig.save(context, update);
        return config;
    }

    private void startHttpServer() {
        try {
            restartHttpServer(RemoteAccessConfig.load(this));
        } catch (IOException ignored) {
        }
    }

    private void restartHttpServer(RemoteAccessConfig config) throws IOException {
        String bindHost = config.effectiveBindHost();
        int bindPort = config.port;
        synchronized (serverLock) {
            if (serverSocket != null && !serverSocket.isClosed()
                    && bindHost.equals(activeBindHost) && bindPort == activeBindPort) {
                activeRemoteServing = remoteServing(config, activeBindHost);
                return;
            }
            ServerSocket oldSocket = serverSocket;
            String oldBindHost = activeBindHost;
            int oldBindPort = activeBindPort;
            boolean oldRemoteServing = activeRemoteServing;
            ServerSocket nextSocket = null;
            try {
                nextSocket = bindServerSocket(bindHost, bindPort);
            } catch (IOException first) {
                if (oldSocket == null || oldSocket.isClosed()) throw first;
                closeHttpServerLocked();
                try {
                    nextSocket = bindServerSocket(bindHost, bindPort);
                } catch (IOException second) {
                    restoreHttpServer(oldBindHost, oldBindPort, oldRemoteServing);
                    throw second;
                }
            }
            closeHttpServerLocked();
            startHttpServerLocked(nextSocket, config, bindHost, bindPort);
        }
    }

    private static ServerSocket bindServerSocket(String bindHost, int bindPort) throws IOException {
        return new ServerSocket(bindPort, 20, InetAddress.getByName(bindHost));
    }

    private void startHttpServerLocked(ServerSocket socket, RemoteAccessConfig config, String bindHost, int bindPort) {
        serverSocket = socket;
        activeBindHost = bindHost;
        activeBindPort = bindPort;
        activeRemoteServing = remoteServing(config, bindHost);
        Thread thread = new Thread(() -> runHttpServer(socket), "henyo-http");
        thread.setDaemon(true);
        serverThread = thread;
        thread.start();
    }

    private void restoreHttpServer(String bindHost, int bindPort, boolean remoteServing) {
        try {
            ServerSocket restoredSocket = bindServerSocket(bindHost, bindPort);
            serverSocket = restoredSocket;
            activeBindHost = bindHost;
            activeBindPort = bindPort;
            activeRemoteServing = remoteServing;
            Thread thread = new Thread(() -> runHttpServer(restoredSocket), "henyo-http");
            thread.setDaemon(true);
            serverThread = thread;
            thread.start();
        } catch (IOException ignored) {
            serverSocket = null;
            activeRemoteServing = false;
        }
    }

    private void runHttpServer(ServerSocket socket) {
        while (running && !socket.isClosed()) {
            try {
                Socket client = socket.accept();
                synchronized (clientSocketsLock) {
                    clientSockets.add(client);
                }
                try {
                    clientExecutor.execute(() -> handleClient(client));
                } catch (RejectedExecutionException rejected) {
                    forgetAndCloseClient(client);
                }
            } catch (IOException ignored) {
                break;
            }
        }
    }

    private void closeHttpServer() {
        synchronized (serverLock) {
            closeHttpServerLocked();
        }
    }

    private void closeHttpServerLocked() {
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            serverSocket = null;
        }
        List<Socket> sockets;
        synchronized (clientSocketsLock) {
            sockets = new ArrayList<>(clientSockets);
            clientSockets.clear();
            authorizedHttpClients.clear();
        }
        for (Socket socket : sockets) {
            closeQuietly(socket);
        }
        serverThread = null;
        activeRemoteServing = false;
    }

    private static boolean remoteServing(RemoteAccessConfig config, String actualBindHost) {
        try {
            return config.enabled && !InetAddress.getByName(actualBindHost).isLoopbackAddress();
        } catch (Exception ignored) {
            return false;
        }
    }

    private void handleClient(Socket socket) {
        long receivedNanos = System.nanoTime();
        try (socket) {
            InetAddress sourceAddress = socket.getInetAddress();
            HttpRequestReader.Request request;
            try {
                request = HttpRequestReader.read(socket);
            } catch (HttpRequestReader.Failure e) {
                writeHttpResponse(socket.getOutputStream(), json(e.status,
                        "{\"ok\":false,\"code\":\"" + e.code + "\",\"error\":\"" + e.code
                                + "\",\"outcome\":\"not_applied\"}"));
                return;
            }
            if (request == null) return;
            InputStream in = request.input;
            String method = request.method;
            String target = request.target;
            Map<String, String> headers = request.headers;
            String body = request.body;

            RemoteAccessConfig config = RemoteAccessConfig.load(this);
            int sourceClass = new SourceAccessFilter(config.enabled, config.allowedCidrs).classify(sourceAddress);
            Response response = sourcePolicy(method, target, sourceClass);
            if (response == null && isWebSocketUpgrade(method, target, headers)) {
                handleWebSocket(socket, in, headers, sourceClass, sourceAddress);
                return;
            }
            if (response == null) {
                response = authPolicy(method, target, sourceClass, headers.get("authorization"), sourceAddress);
            }
            if (response == null) {
                String token = bearerToken(headers.get("authorization"));
                if (!token.isEmpty()) {
                    BearerTokenManager.Verification verification = tokens().verify(token, "http-request");
                    if (verification.ok) synchronized (clientSocketsLock) { authorizedHttpClients.put(socket, verification.record.id); }
                }
                requestBearerToken.set(token);
                requestSensitiveGrant.set(false);
                requestTargetContextId.set(targetContextIdForToken(token));
                requestControlTicket.set(controlOwnership.ticket());
                requestMutationAccepted.set(false);
                try {
                    Map<String, String> budgetParams = parseJsonObject(body);
                    budgetParams.putAll(parseQuery(target.contains("?") ? target.substring(target.indexOf('?') + 1) : ""));
                    requestTaskId.set(taskIdFor(budgetParams));
                    OperationDeadline deadline = deadlineFor(budgetParams, receivedNanos, 120_000L);
                    if (deadline == null) throw new OperationFailure("op_invalid", 400, "not_applied");
                    requestDeadline.set(deadline);
                    checkDeadline();
                    Response routed = route(method, target, body);
                    requireRouteScope(pathOnly(target));
                    requireUsedSensitiveGrant();
                    response = withFailureOutcome(routed);
                } catch (ControlOwnership.Unavailable e) {
                    response = json(409, "{\"ok\":false,\"code\":\"" + e.code + "\",\"error\":\"" + e.code
                            + "\",\"outcome\":\"" + failureOutcome("not_applied") + "\"}");
                } catch (OperationFailure e) {
                    response = json(e.status, "{\"ok\":false,\"code\":\"" + e.code
                            + "\",\"error\":\"" + e.code + "\",\"outcome\":\"" + failureOutcome(e.outcome) + "\"}");
                } catch (RuntimeException e) {
                    response = json(500, "{\"ok\":false,\"code\":\"op_failed\",\"error\":\"op_failed\",\"outcome\":\""
                            + failureOutcome("not_applied") + "\"}");
                } finally {
                    requestBearerToken.remove();
                    requestTargetContextId.remove();
                    requestControlTicket.remove();
                    requestDeadline.remove();
                    requestTaskId.remove();
                    requestMutationAccepted.remove();
                    requestSensitiveGrant.remove();
                    requestVisualCue.remove();
                }
            }
            byte[] responseBody = response.body;
            OutputStream out = socket.getOutputStream();
            writeHttpResponse(out, response);
        } catch (IOException ignored) {
        } finally {
            synchronized (clientSocketsLock) {
                clientSockets.remove(socket);
                authorizedHttpClients.remove(socket);
            }
        }
    }

    private void forgetAndCloseClient(Socket socket) {
        synchronized (clientSocketsLock) {
            clientSockets.remove(socket);
            authorizedHttpClients.remove(socket);
        }
        closeQuietly(socket);
    }

    private static void closeQuietly(Socket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    private static void writeHttpResponse(OutputStream out, Response response) throws IOException {
        byte[] responseBody = response.body;
        StringBuilder headers = new StringBuilder("HTTP/1.1 ").append(response.status).append("\r\n")
                .append("Content-Type: ").append(response.contentType).append("\r\n")
                .append("Content-Length: ").append(responseBody.length).append("\r\n");
        for (Map.Entry<String, String> header : response.headers.entrySet()) {
            headers.append(header.getKey()).append(": ").append(header.getValue()).append("\r\n");
        }
        headers.append("Connection: close\r\n\r\n");
        out.write(headers.toString().getBytes(StandardCharsets.UTF_8));
        out.write(responseBody);
        out.flush();
    }

    private boolean isWebSocketUpgrade(String method, String target, Map<String, String> headers) {
        return "GET".equals(method)
                && "/v1/ws/control".equals(pathOnly(target))
                && headerContains(headers.get("upgrade"), "websocket")
                && headerContains(headers.get("connection"), "upgrade");
    }

    private void handleWebSocket(Socket socket, InputStream in, Map<String, String> headers,
                                 int sourceClass, InetAddress sourceAddress) throws IOException {
        String key = headers.get("sec-websocket-key");
        if (key == null || key.trim().isEmpty()) {
            writeHttpResponse(socket.getOutputStream(), json(400, "{\"ok\":false,\"error\":\"bad_request\",\"code\":\"bad_request\"}"));
            return;
        }
        boolean authenticated = sourceClass == SourceAccessFilter.SOURCE_LOCALHOST;
        String sessionToken = "";
        String sessionTokenId = "";
        String authorization = headers.get("authorization");
        if (authorization != null && !authorization.trim().isEmpty()) {
            authenticated = false;
            BearerAuthPolicy.ParsedAuthorization parsed = BearerAuthPolicy.parse(authorization);
            if (parsed.status == BearerAuthPolicy.AUTH_PRESENT) {
                BearerTokenManager.Verification verification = tokens().verify(parsed.token, sourceAddress.getHostAddress());
                if (verification.ok) {
                    authenticated = true;
                    sessionToken = parsed.token;
                    sessionTokenId = verification.record.id;
                } else if (sourceClass != SourceAccessFilter.SOURCE_LOCALHOST) {
                    authenticated = false;
                }
            }
        }

        OutputStream out = socket.getOutputStream();
        out.write(("HTTP/1.1 101 Switching Protocols\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: " + WebSocketProtocol.acceptKey(key) + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();

        WsSession session = new WsSession(socket, out);
        session.authenticated = authenticated;
        session.sessionTokenId = sessionTokenId;
        session.sessionToken = sessionToken;
        registerWsSession(session);
        attachTargetHistory(session);
        try {
            session.sendText(sessionReadyJson(authenticated));
            if (authenticated) {
                session.sendText("{\"type\":\"event\",\"event\":\"session.authenticated\"}");
            }
            while (running && !socket.isClosed() && !session.closed) {
                long now = SystemClock.elapsedRealtime();
                if (WebSocketSessionPolicy.isControlIdle(session.lastControlActivityElapsedRealtimeMs, now)) {
                    if (session.operations.hasWork()) session.touchControlActivity();
                    else { closeIdleWsSession(session); return; }
                }
                WebSocketProtocol.DecodedFrame frame;
                try {
                    frame = readWsFrame(socket, in, WebSocketSessionPolicy.controlIdleDeadlineMs(
                            session.lastControlActivityElapsedRealtimeMs));
                } catch (WsFirstByteTimeout idle) {
                    // No frame byte was consumed: completion may have refreshed the idle clock.
                    if (session.operations.hasWork()) session.touchControlActivity();
                    else if (WebSocketSessionPolicy.isControlIdle(session.lastControlActivityElapsedRealtimeMs,
                            SystemClock.elapsedRealtime())) { closeIdleWsSession(session); return; }
                    continue;
                } catch (SocketTimeoutException partialFrameTimedOut) {
                    closeIdleWsSession(session);
                    return;
                }
                if (frame.opcode == WebSocketProtocol.OPCODE_CLOSE) {
                    session.closeFromPeer();
                    return;
                }
                if (frame.opcode == WebSocketProtocol.OPCODE_PING) {
                    session.sendFrame(WebSocketProtocol.encodePong(frame.payload));
                    continue;
                }
                if (frame.opcode == WebSocketProtocol.OPCODE_PONG) {
                    continue;
                }
                long receivedNanos = System.nanoTime();
                Map<String, String> message = parseJsonObject(frame.text);
                String type = message.getOrDefault("type", "");
                String id = message.getOrDefault("id", "");
                if ("ping".equals(type)) {
                    session.sendText("{\"type\":\"pong\",\"id\":\"" + escape(id) + "\"}");
                } else if ("hello".equals(type)) {
                    session.sendText(sessionReadyJson(authenticated));
                } else if ("auth".equals(type)) {
                    if (session.operations.hasWork()) {
                        sendWsError(session, id, "session_busy", "Wait for pending operations before authenticating again");
                        continue;
                    }
                    BearerTokenManager.Verification verification = tokens().verify(message.get("token"), sourceAddress.getHostAddress());
                    if (verification.ok) {
                        if (!session.sessionTokenId.equals(verification.record.id)
                                && controlOwnership.owner().equals(session.sessionTokenId.isEmpty()
                                        ? "local" : "token:" + session.sessionTokenId)) {
                            sendWsError(session, id, "control_owned", "Disconnect before changing the controlling client identity");
                            continue;
                        }
                        authenticated = true;
                        sessionToken = message.get("token");
                        session.authenticated = true;
                        session.sessionToken = sessionToken;
                        session.sessionTokenId = verification.record.id;
                        attachTargetHistory(session);
                        session.touchControlActivity();
                        refreshConnectionStatusOverlay();
                        session.sendText("{\"type\":\"result\",\"id\":\"" + escape(id) + "\",\"ok\":true,\"result\":{\"authenticated\":true}}");
                        session.sendText("{\"type\":\"event\",\"event\":\"session.authenticated\",\"tokenId\":\"" + escape(verification.record.id) + "\"}");
                    } else {
                        sendWsError(session, id, verification.revoked ? "auth_revoked" : "auth_invalid", "Bearer token is invalid");
                    }
                } else if (!authenticated) {
                    sendWsError(session, id, "auth_required", "Bearer token required");
                } else {
                    if (sourceClass == SourceAccessFilter.SOURCE_ALLOWED_REMOTE) {
                        BearerTokenManager.Verification verification = tokens().verify(sessionToken, sourceAddress.getHostAddress());
                        if (!verification.ok) {
                            authenticated = false;
                            sessionToken = "";
                            session.authenticated = false;
                            refreshConnectionStatusOverlay();
                            sendWsError(session, id, verification.revoked ? "auth_revoked" : "auth_invalid", "Bearer token is invalid");
                            continue;
                        }
                    }
                    if ("batch".equals(type) || "call".equals(type)) {
                        boolean batch = "batch".equals(type);
                        String op = message.getOrDefault("op", "");
                        if (id.isEmpty() || (!batch && op.isEmpty())) {
                            sendWsError(session, id, "op_invalid", "Call/batch frames require id and calls require op");
                            continue;
                        }
                        OperationDeadline deadline = deadlineFor(message, receivedNanos, batch ? 300_000L : 120_000L);
                        if (deadline == null) {
                            sendWsError(session, id, "op_invalid", "Invalid timeoutMs");
                            continue;
                        }
                        String taskId;
                        try { taskId = taskIdFor(message); }
                        catch (OperationFailure failure) {
                            sendWsError(session, id, failure.code, failure.code);
                            continue;
                        }
                        // Capture identity, ticket and deadline on admission, never after queueing.
                        long ticket = controlOwnership.ticket();
                        String token = session.sessionToken, tokenId = session.sessionTokenId;
                        session.touchControlActivity();
                        if (!session.operations.submit(() -> executeQueuedWsOperation(session, id, op,
                                frame.text, batch, taskId, token, tokenId, ticket, deadline, receivedNanos)))
                            sendWsError(session, id, "session_busy", "Session operation queue is full");
                    } else {
                        sendWsError(session, id, "op_invalid", "Call frames require type, id, and op");
                    }
                }
            }
        } catch (IOException | WebSocketProtocol.WebSocketProtocolException ignored) {
        } finally {
            unregisterWsSession(session);
        }
    }

    private void executeQueuedWsOperation(WsSession session, String id, String op, String frameText,
                                          boolean batch, String taskId, String token, String tokenId,
                                          long ticket, OperationDeadline deadline, long receivedNanos) {
        requestWsSession.set(session);
        requestDeadline.set(deadline);
        requestControlTicket.set(ticket);
        requestTaskId.set(taskId);
        requestBearerToken.set(token);
        requestTargetContextId.set(tokenId.isEmpty() ? "local" : "token:" + tokenId);
        try {
            if (session.closed || !session.authenticated || !token.equals(session.sessionToken)
                    || !tokenId.equals(session.sessionTokenId))
                throw new ControlOwnership.Unavailable("control_stopped");
            WsCallResult result = null;
            synchronized (controlExecutionLock) {
                performanceMetrics.phases.record(PhaseTimings.Phase.REQUEST_QUEUE, System.nanoTime() - receivedNanos);
                checkDeadline();
                lastTargetContextId = requestTargetContextId.get();
                if (batch) executeWsBatch(session, id, frameText);
                else result = executeWsCall(session, id, op, frameText);
            }
            if (!batch) {
                session.sendText(result.toFrameJson());
                if (!session.closed)
                    schedulePostActionBurst(session, result, WsOperation.specFor(op),
                            actionIdFor(parseJsonObject(frameText), id));
            }
        } catch (ControlOwnership.Unavailable unavailable) {
            sendQueuedFailure(session, id, unavailable.code, failureOutcome("not_applied"));
        } catch (OperationFailure failure) {
            sendQueuedFailure(session, id, failure.code, failureOutcome(failure.outcome));
        } catch (IOException disconnected) {
            unregisterWsSession(session);
        } catch (RuntimeException failure) {
            sendQueuedFailure(session, id, "op_failed", failureOutcome("not_applied"));
        } finally {
            requestWsSession.remove();
            requestDeadline.remove();
            requestControlTicket.remove();
            requestTaskId.remove();
            requestBearerToken.remove();
            requestTargetContextId.remove();
            requestWorkflowTarget.remove();
            requestAssistanceEpoch.remove();
            requestMutationAccepted.remove();
            requestSensitiveGrant.remove();
            requestVisualCue.remove();
            session.touchControlActivity();
        }
    }

    private void sendQueuedFailure(WsSession session, String id, String code, String outcome) {
        try { session.sendText(WsCallResult.failure(id, code, outcome, 0L).toFrameJson()); }
        catch (IOException disconnected) { unregisterWsSession(session); }
    }

    private static void closeIdleWsSession(WsSession session) throws IOException {
        session.sendText("{\"type\":\"event\",\"event\":\"session.closing\",\"reason\":\"idle_timeout\"}");
        session.sendClose(1000, "idle_timeout");
    }

    private WsCallResult executeWsCall(WsSession session, String id, String op, String frameText) {
        String contextId = session == null || session.sessionTokenId.isEmpty()
                ? "local" : "token:" + session.sessionTokenId;
        String parentContextId = requestTargetContextId.get();
        String parentBearerToken = requestBearerToken.get();
        requestTargetContextId.set(contextId);
        requestBearerToken.set(session == null ? "" : session.sessionToken);
        lastTargetContextId = contextId;
        OperationDeadline parentDeadline = requestDeadline.get();
        String parentTaskId = requestTaskId.get();
        boolean parentMutation = requestMutationAccepted.get();
        boolean parentSensitiveGrant = requestSensitiveGrant.get();
        requestSensitiveGrant.set(false);
        requestMutationAccepted.set(false);
        try {
            Map<String, String> envelope = parseJsonObject(frameText);
            if (envelope.containsKey("taskId")) requestTaskId.set(taskIdFor(envelope));
            if (envelope.containsKey("timeoutMs")) {
                OperationDeadline child = deadlineFor(envelope, System.nanoTime(), 120_000L);
                if (child == null) return WsCallResult.failure(id, "op_invalid", "not_applied", 0L);
                long limit = longParam(envelope, "timeoutMs", 120_000L);
                requestDeadline.set(parentDeadline == null ? child : parentDeadline.limitedFrom(System.nanoTime(), limit));
            }
            checkDeadline();
            WsCallResult result = executeWsCallInContext(session, id, op, frameText);
            requireScope(requestBearerToken.get(), BearerTokenManager.SCOPE_CONTROL, "control_permission_required");
            requireUsedSensitiveGrant();
            return result;
        } catch (ControlOwnership.Unavailable e) {
            return WsCallResult.failure(id, e.code, failureOutcome("not_applied"), 0L);
        } catch (OperationFailure e) {
            return WsCallResult.failure(id, e.code, failureOutcome(e.outcome), 0L);
        } catch (RuntimeException e) {
            return WsCallResult.failure(id, "op_failed", failureOutcome("not_applied"), 0L);
        } finally {
            if (parentDeadline == null) requestDeadline.remove(); else requestDeadline.set(parentDeadline);
            if (parentTaskId == null) requestTaskId.remove(); else requestTaskId.set(parentTaskId);
            requestMutationAccepted.set(parentMutation);
            requestSensitiveGrant.set(parentSensitiveGrant);
            requestVisualCue.remove();
            if (parentContextId == null) requestTargetContextId.remove(); else requestTargetContextId.set(parentContextId);
            if (parentBearerToken == null) requestBearerToken.remove(); else requestBearerToken.set(parentBearerToken);
        }
    }

    private WsCallResult executeWsCallInContext(WsSession session, String id, String op, String frameText) {
        long started = System.currentTimeMillis();
        WsOperation.OperationSpec spec = WsOperation.specFor(op);
        if (spec == null) {
            return WsCallResult.error(id, "op_unknown", "Unknown WS operation", elapsed(started));
        }
        String paramsJson = extractJsonMemberObject(frameText, "params");
        Map<String, String> parsedParams = parseJsonObject(paramsJson);
        if (session != null && (!session.authenticated || session.closed)) {
            return WsCallResult.error(id, "auth_revoked", "Client access is no longer active", elapsed(started));
        }
        requireScope(session == null ? "" : session.sessionToken,
                BearerTokenManager.SCOPE_CONTROL, "control_permission_required");
        if (WsOperation.OP_TASK_START.equals(spec.op)) {
            String taskId = requestTaskId.get();
            if (taskId == null || taskId.isEmpty())
                throw new OperationFailure("task_id_required", 400, "not_applied");
            synchronized (controlOwnership) {
                TaskLifecycle.Token activeTask = taskLifecycle.active(currentTargetContextId());
                if (activeTask != null && !activeTask.id.equals(taskId))
                    throw new OperationFailure("task_in_progress", 409, "not_applied");
                checkControl();
            }
            noteControlActivity("");
            return WsCallResult.ok(id, "{\"ok\":true,\"taskId\":\"" + escape(taskId) + "\"}", elapsed(started));
        }
        if (WsOperation.OP_WORKFLOW_RUN.equals(spec.op)) return executeWorkflow(session, id, paramsJson, started);
        if (WsOperation.OP_ASSISTANCE_STATUS.equals(spec.op))
            return WsCallResult.ok(id, D1Runtime.get(this).statusJson(), elapsed(started));
        if (WsOperation.OP_ASSISTANCE_PREPARE.equals(spec.op)) {
            checkAssistanceAdmission(session);
            D1Runtime runtime = D1Runtime.get(this);
            long epoch = runtime.epoch();
            if (!runtime.enabled()) return WsCallResult.failure(id, "assistance_disabled", "not_applied", elapsed(started));
            runtime.prepare();
            checkAssistanceAdmission(session);
            if (!runtime.enabled() || runtime.epoch() != epoch)
                return WsCallResult.failure(id, "assistance_disabled", "not_applied", elapsed(started));
            return WsCallResult.ok(id, runtime.statusJson(), elapsed(started));
        }
        if (WsOperation.OP_ASSISTANCE_EVALUATE.equals(spec.op)) {
            try {
                Runnable guard = () -> checkAssistanceAdmission(session);
                guard.run();
                WorkflowJson.checkBounded(paramsJson);
                org.json.JSONObject response = D1Runtime.get(this).evaluate(new org.json.JSONObject(paramsJson), guard);
                return WsCallResult.ok(id, response.toString(), elapsed(started));
            } catch (D1Runtime.Failure failure) {
                return WsCallResult.failure(id, failure.code, "not_applied", elapsed(started));
            } catch (org.json.JSONException invalid) {
                return WsCallResult.failure(id, "assistance_invalid", "not_applied", elapsed(started));
            }
        }
        if (("POST".equals(spec.httpMethod) && !WsOperation.OP_UI_FIND.equals(spec.op)
                && !WsOperation.OP_UI_WAIT.equals(spec.op)) || WsOperation.OP_TERMUX_EXEC.equals(spec.op)
                || WsOperation.OP_TASK_PROGRESS_SET.equals(spec.op)) checkControl();
        if (WsOperation.OP_TERMUX_EXEC.equals(spec.op)) {
            BearerTokenManager.Verification authorization = authorizedTermuxToken(session);
            if (!authorization.ok || !authorization.record.hasScope(BearerTokenManager.SCOPE_TERMUX_COMMAND)) {
                return WsCallResult.error(id, "termux_permission_required",
                        "This paired client is not allowed to run Termux commands", elapsed(started));
            }
        }
        if (WsOperation.OP_TASK_PROGRESS_SET.equals(spec.op)) {
            TaskProgressParams progress;
            try {
                progress = parseTaskProgressParams(paramsJson);
            } catch (IllegalArgumentException e) {
                return WsCallResult.error(id, "op_invalid",
                        "Progress fields have invalid types", elapsed(started));
            }
            ConnectionStatusOverlay overlay = connectionStatusOverlay;
            if (progress.stepsPresent) {
                if (progress.completedPresent || progress.currentPresent) {
                    return WsCallResult.error(id, "op_invalid",
                            "Structured progress cannot include completed or current", elapsed(started));
                }
                int result = overlay == null ? TaskProgressModel.UPDATE_UNAVAILABLE
                        : overlay.setTaskProgressPlan(session, progress.goal, progress.steps,
                                progress.replan, activePresentationGuard());
                if (result == TaskProgressModel.UPDATE_INVALID) {
                    return WsCallResult.error(id, "op_invalid",
                            "Structured progress requires a goal and one to six valid steps",
                            elapsed(started));
                }
                if (result == TaskProgressModel.UPDATE_PLAN_MISMATCH) {
                    return WsCallResult.error(id, "op_invalid",
                            "Progress plan differs; set replan true to replace it", elapsed(started));
                }
                if (result == TaskProgressModel.UPDATE_UNAVAILABLE) {
                    return WsCallResult.error(id, "progress_unavailable",
                            "Task progress overlay unavailable", elapsed(started));
                }
                return WsCallResult.ok(id, "{\"ok\":true,\"applied\":true}", elapsed(started));
            }
            if (progress.replanPresent) {
                return WsCallResult.error(id, "op_invalid",
                        "Replan requires structured progress steps", elapsed(started));
            }
            String goal = TaskProgressModel.sanitize(progress.goal);
            String current = TaskProgressModel.sanitize(progress.current);
            List<String> completed = progress.completed;
            boolean hasCompleted = false;
            for (String value : completed) {
                if (!TaskProgressModel.sanitize(value).isEmpty()) {
                    hasCompleted = true;
                    break;
                }
            }
            if (goal.isEmpty() && current.isEmpty() && !hasCompleted) {
                return WsCallResult.error(id, "op_invalid",
                        "Progress set requires goal, completed, or current", elapsed(started));
            }
            if (overlay == null || !overlay.setTaskProgress(session, goal, completed, current, activePresentationGuard())) {
                return WsCallResult.error(id, "progress_unavailable",
                        "Task progress overlay unavailable", elapsed(started));
            }
            return WsCallResult.ok(id, "{\"ok\":true,\"applied\":true}", elapsed(started));
        }
        if (WsOperation.OP_TASK_PROGRESS_FINISH.equals(spec.op)) {
            ConnectionStatusOverlay overlay = connectionStatusOverlay;
            TaskLifecycle.Token completed = finishCurrentTask();
            boolean cleared = overlay != null && overlay.completeTask("Completed", completed, presentationGuard(completed));
            return WsCallResult.ok(id, "{\"ok\":true,\"applied\":true,\"cleared\":" +
                    cleared + ",\"controlState\":\"available\"}", elapsed(started));
        }
        if (WsOperation.OP_TASK_COMPLETION_SHOW.equals(spec.op)) {
            String message;
            try {
                message = parseTaskCompletionMessage(paramsJson);
            } catch (IllegalArgumentException e) {
                return WsCallResult.error(id, "completion_invalid",
                        "Completion message must be a non-empty string", elapsed(started));
            }
            int validation = CompletionMessageModel.validate(message);
            if (validation == CompletionMessageModel.SHOW_TOO_LONG) {
                return WsCallResult.error(id, "completion_too_long",
                        "Completion message exceeds 250 Unicode code points", elapsed(started));
            }
            if (validation != CompletionMessageModel.SHOW_ACCEPTED) {
                return WsCallResult.error(id, "completion_invalid",
                        "Completion message must be a non-empty string", elapsed(started));
            }
            ConnectionStatusOverlay overlay = connectionStatusOverlay;
            TaskLifecycle.Token completed = finishCurrentTask();
            boolean shown = overlay != null && overlay.completeTask(message, completed, presentationGuard(completed));
            return WsCallResult.ok(id, "{\"ok\":true,\"applied\":true,\"controlState\":\"available\",\"presentationAccepted\":"
                    + shown + "}", elapsed(started));
        }
        noteControlActivity(displaySummary(frameText));
        if (isUserVisibleObservation(spec.op)) {
            noteObservation(id + ":" + spec.op + ":" + started);
        }
        if (WsOperation.OP_UI_OBSERVE.equals(spec.op)) {
            return executeUiObserve(id, parseJsonObject(paramsJson), started);
        }
        if (WsOperation.OP_UI_TREE.equals(spec.op)) {
            UiTreeSnapshot snapshot = captureUiTreeSnapshot("direct", "", parseJsonObject(paramsJson));
            if (snapshot == null || !snapshot.ok()) {
                return WsCallResult.error(id, snapshot == null ? "tree_unavailable" : snapshot.errorCode,
                        "UI tree unavailable", elapsed(started));
            }
            return WsCallResult.ok(id, snapshot.toObservationTreeJson(), elapsed(started));
        }
        if (WsOperation.OP_SCREEN_SCREENSHOT.equals(spec.op)) {
            return executeWsScreenshot(id, parseJsonObject(paramsJson), started);
        }
        if (WsOperation.OP_APP_LIST.equals(spec.op)) {
            return WsCallResult.ok(id, appList(parseJsonObject(paramsJson)), elapsed(started));
        }
        if (WsOperation.OP_APP_OPEN_URI.equals(spec.op)) {
            return executeWsOpenUri(id, paramsJson, started);
        }
        if (WsOperation.OP_TERMUX_EXEC.equals(spec.op)) {
            return executeWsTermux(id, paramsJson, started);
        }
        Map<String, String> queryParams = "GET".equals(spec.httpMethod)
                ? parseJsonObject(paramsJson)
                : new HashMap<String, String>();
        Response response = withFailureOutcome(routeV1(spec.httpMethod, spec.httpPath, queryParams, paramsJson));
        long duration = System.currentTimeMillis() - started;
        if (spec.binaryResult) {
            if (!response.status.startsWith("200 ")) {
                String errorBody = new String(response.body, StandardCharsets.UTF_8);
                Map<String, String> error = parseJsonObject(errorBody);
                String code = error.getOrDefault("code", error.getOrDefault("error", "op_failed"));
                return WsCallResult.error(id, code, code, duration);
            }
            String payload = "{\"ok\":true,\"contentType\":\"" + escape(response.contentType) +
                    "\",\"encoding\":\"base64\",\"byteLength\":" + response.body.length +
                    ",\"data\":\"" + Base64.getEncoder().encodeToString(response.body) + "\"}";
            return WsCallResult.ok(id, payload, duration);
        }
        String body = new String(response.body, StandardCharsets.UTF_8);
        if (!response.status.startsWith("200 ")) {
            Map<String, String> error = parseJsonObject(body);
            String code = error.getOrDefault("code", error.getOrDefault("error", "op_failed"));
            return WsCallResult.failure(id, code, error.getOrDefault("outcome", failureOutcome("not_applied")), duration);
        }
        return WsCallResult.ok(id, body, duration);
    }

    private void executeWsBatch(WsSession session, String id, String frameText) throws IOException {
        checkDeadline();
        long started = System.currentTimeMillis();
        Map<String, String> batch = parseJsonObject(frameText);
        boolean stopOnError = boolParam(batch, "stopOnError", true);
        List<String> steps = extractJsonObjectArray(frameText, "steps");
        if (steps.isEmpty()) {
            sendWsError(session, id, "op_invalid", "Batch requires at least one step");
            return;
        }
        for (String step : steps) {
            if (WsOperation.OP_WORKFLOW_RUN.equals(WsOperation.normalizeOp(parseJsonObject(step).get("op")))) {
                sendWsError(session, id, "workflow_in_batch", "Workflows require a standalone call");
                return;
            }
        }
        noteControlActivity(displaySummary(frameText));
        StringBuilder stepJson = new StringBuilder("[");
        boolean stopped = false;
        boolean shouldBurst = false;
        for (int i = 0; i < steps.size(); i++) {
            checkRequestSession();
            if (requestDeadline.get() != null && requestDeadline.get().expired(System.nanoTime())) {
                if (i > 0) stepJson.append(",");
                stepJson.append(WsCallResult.failure("batch-timeout", "batch_timeout", "not_applied", elapsed(started)).toStepJson());
                stopped = true;
                break;
            }
            String step = steps.get(i);
            Map<String, String> stepMessage = parseJsonObject(step);
            String stepId = stepMessage.getOrDefault("id", "step-" + (i + 1));
            String op = stepMessage.getOrDefault("op", "");
            WsCallResult result = op.isEmpty()
                    ? WsCallResult.error(stepId, "op_invalid", "Step requires op", 0)
                    : executeWsCall(session, stepId, op, step);
            if (result.ok && shouldPushTree(WsOperation.specFor(op))) {
                shouldBurst = true;
            }
            if (i > 0) stepJson.append(",");
            stepJson.append(result.toStepJson());
            if (!result.ok && stopOnError) {
                stopped = true;
                break;
            }
        }
        stepJson.append("]");
        session.sendText("{\"type\":\"result\",\"id\":\"" + escape(id) + "\",\"ok\":true,\"result\":{\"ok\":true,\"stoppedOnError\":" +
                stopped + ",\"steps\":" + stepJson + "},\"durationMs\":" + elapsed(started) + "}");
        if (shouldBurst) {
            schedulePostActionBurst(session, "after_action", actionIdFor(batch, id));
        }
        if (boolParam(batch, "returnTree", false)
                && (requestDeadline.get() == null || !requestDeadline.get().expired(System.nanoTime()))) {
            sendTreeEvent(session, "batch_return_tree", "", true, false, true);
        }
    }

    private static long elapsed(long started) {
        return Math.max(0, System.currentTimeMillis() - started);
    }

    private WsCallResult executeWsScreenshot(String id, Map<String, String> params, long started) {
        ScreenshotCapture capture = captureScreenshot(params);
        if (capture.bytes == null) {
            String code = capture.error == null ? "capture_failed" : capture.error;
            return WsCallResult.error(id, code, code, elapsed(started));
        }
        String payload = "{\"ok\":true,\"contentType\":\"image/png\",\"encoding\":\"base64\",\"byteLength\":" +
                capture.bytes.length + ",\"data\":\"" + Base64.getEncoder().encodeToString(capture.bytes) +
                "\",\"serviceEpoch\":\"" + escape(serviceEpoch) +
                "\",\"captureTimestampElapsedRealtimeMs\":" + capture.timestampElapsedRealtimeMs +
                ",\"captureBeginElapsedRealtimeMs\":" + capture.beginElapsedRealtimeMs +
                ",\"captureEndElapsedRealtimeMs\":" + capture.endElapsedRealtimeMs +
                ",\"coordinates\":" + capture.coordinateJson() + "}";
        return WsCallResult.ok(id, payload, elapsed(started));
    }

    private BearerTokenManager.Verification authorizedTermuxToken(WsSession session) {
        if (session == null || session.sessionToken == null || session.sessionToken.isEmpty()) {
            return BearerTokenManager.Verification.invalid();
        }
        BearerTokenManager.Verification verification = tokens().verify(session.sessionToken, "ws-termux");
        if (!verification.ok) {
            session.sessionTokenId = "";
            return verification;
        }
        session.sessionTokenId = verification.record.id;
        return verification;
    }

    private void checkAssistanceAdmission(WsSession session) {
        checkDeadline();
        if (session != null && (session.closed || !session.authenticated))
            throw new ControlOwnership.Unavailable("control_stopped");
        requireScope(requestBearerToken.get(), BearerTokenManager.SCOPE_CONTROL, "control_permission_required");
        synchronized (controlOwnership) {
            Long ticket = requestControlTicket.get();
            if (ticket == null || controlOwnership.stopped() || ticket != controlOwnership.ticket())
                throw new ControlOwnership.Unavailable("control_stopped");
            if (!controlOwnership.isCurrent(ticket, currentTargetContextId()))
                throw new ControlOwnership.Unavailable("control_owned");
        }
    }

    private OperationTargetConstraint workflowConstraint(OperationTargetConstraint requested) {
        ConditionalWorkflow.Target target = requestWorkflowTarget.get();
        if (target == null) return requested;
        OperationTargetConstraint value = requested == null ? OperationTargetConstraint.none() : requested;
        if (!value.valid || (value.hasPackage() && !target.packageName.equals(value.packageName))
                || (value.hasWindow() && value.windowId != target.windowId)
                || (value.hasDisplay() && value.displayId != target.displayId))
            throw new OperationFailure("workflow_target_changed", 409, "not_applied");
        // A window-only constraint is a hard pin; package-based recreation fallback is disabled.
        return OperationTargetConstraint.exact("", target.windowId, target.displayId);
    }

    private void requireWorkflowRoot(AccessibilityNodeInfo root) {
        ConditionalWorkflow.Target target = requestWorkflowTarget.get();
        if (target == null) return;
        if (root == null || root.getWindowId() != target.windowId
                || !target.packageName.equals(str(root.getPackageName())))
            throw new OperationFailure("workflow_target_changed", 409, "not_applied");
        AccessibilityWindowInfo window = root.getWindow();
        try {
            if (window == null || (!window.isActive() && !window.isFocused())
                    || (Build.VERSION.SDK_INT >= 30 ? window.getDisplayId() : Display.DEFAULT_DISPLAY) != target.displayId)
                throw new OperationFailure("workflow_target_changed", 409, "not_applied");
        } finally { if (window != null) window.recycle(); }
    }

    private void requireWorkflowNodePoint(AccessibilityNodeInfo node, List<AccessibilityWindowInfo> windows,
                                          AccessibilityWindowInfo window, AccessibilityNodeInfo root) {
        if (requestWorkflowTarget.get() == null) return;
        Rect point = new Rect(); node.getBoundsInScreen(point);
        int index = windows.indexOf(window);
        if (index < 0 || point.isEmpty() || !node.isVisibleToUser()
                || !targetSnapshot(windows, index, root, str(root.getPackageName())).actionableRegion
                        .contains(point.centerX(), point.centerY()))
            throw new OperationFailure("workflow_target_changed", 409, "not_applied");
    }

    private WsCallResult executeWorkflow(WsSession session, String id, String paramsJson, long started) {
        ConditionalWorkflow.Plan plan;
        try { plan = WorkflowJson.parse(paramsJson); }
        catch (org.json.JSONException | IllegalArgumentException invalid) {
            return WsCallResult.failure(id, "workflow_invalid", "not_applied", elapsed(started));
        }
        if (requestTaskId.get() == null || requestTaskId.get().isEmpty())
            return WsCallResult.failure(id, "task_id_required", "not_applied", elapsed(started));
        ConditionalWorkflow.Target previousTarget = requestWorkflowTarget.get();
        OperationDeadline previousDeadline = requestDeadline.get();
        try {
            requestWorkflowTarget.set(plan.target);
            requestDeadline.set(previousDeadline == null ? new OperationDeadline(System.nanoTime(), plan.budgetMs)
                    : previousDeadline.limitedFrom(System.nanoTime(), plan.budgetMs));
            checkControl();
            noteControlActivity("");
            ConditionalWorkflow.Adapter adapter = new ConditionalWorkflow.Adapter() {
                public void checkCurrent() {
                    try { checkControl(); }
                    catch (ControlOwnership.Unavailable unavailable) {
                        throw new OperationFailure(unavailable.code, 409, "not_applied");
                    }
                }
                public long nowMs() { return SystemClock.elapsedRealtime(); }
                public void pause(long millis) throws InterruptedException { Thread.sleep(millis); }
                public ConditionalWorkflow.SemanticResult semantic(ConditionalWorkflow.Target target, ConditionalWorkflow.SemanticCondition condition) {
                    try {
                        D1Runtime runtime=D1Runtime.get(HenyoAccessibilityService.this);
                        if(!runtime.enabled())return new ConditionalWorkflow.SemanticResult(false,"","assistance_disabled");
                        long assistanceEpoch=runtime.epoch();
                        org.json.JSONObject observation=semanticObservation(condition.candidate);
                        org.json.JSONObject question=new org.json.JSONObject().put("type","noul").put("instructions",condition.question);
                        org.json.JSONObject body=new org.json.JSONObject().put("state",observation)
                                .put("questions",new org.json.JSONObject().put("match",question));
                        org.json.JSONObject response=runtime.evaluate(body,HenyoAccessibilityService.this::checkControl);
                        if(!runtime.enabled()||runtime.epoch()!=assistanceEpoch)
                            return new ConditionalWorkflow.SemanticResult(false,"","assistance_disabled");
                        double probability=response.getJSONObject("answers").getJSONObject("match").getDouble("noul");
                        boolean accepted=Double.isFinite(probability)&&probability>=0.85&&probability<=1.0;
                        return new ConditionalWorkflow.SemanticResult(accepted,assistanceEpoch+":"+observation.toString(),
                                accepted?"":probability<=0.15?"workflow_semantic_mismatch":"workflow_semantic_uncertain");
                    } catch(D1Runtime.Failure failure){return new ConditionalWorkflow.SemanticResult(false,"",failure.code);}
                    catch(org.json.JSONException invalid){return new ConditionalWorkflow.SemanticResult(false,"","native_response_invalid");}
                }
                public boolean semanticCurrent(ConditionalWorkflow.Target target,ConditionalWorkflow.SemanticCondition condition,String fingerprint) {
                    D1Runtime runtime=D1Runtime.get(HenyoAccessibilityService.this);
                    if(!runtime.enabled())throw new OperationFailure("assistance_disabled",409,"not_applied");
                    try{
                        long epoch=Long.parseLong(fingerprint.substring(0,fingerprint.indexOf(':')));
                        boolean current=fingerprint.equals(runtime.epoch()+":"+semanticObservation(condition.candidate).toString());
                        if(current)requestAssistanceEpoch.set(epoch);
                        return current;
                    }catch(org.json.JSONException|IllegalArgumentException invalid){return false;}
                }
                public ConditionalWorkflow.Presence probe(ConditionalWorkflow.Target target, ConditionalWorkflow.Selector selector) {
                    long begin;
                    synchronized (uiTreeStateLock) { begin = uiEventSeq; }
                    TargetSnapshot snapshot = resolveTarget(OperationTargetConstraint.none(), true);
                    if (snapshot == null) return ConditionalWorkflow.Presence.UNKNOWN;
                    try {
                        SearchOptions query = new SearchOptions(selector.text.toLowerCase(Locale.ROOT), true, selector.field, false, true);
                        ConditionalWorkflow.Presence presence = WorkflowPredicateProbe.probe(snapshot.root,
                                new WorkflowPredicateProbe.Access<AccessibilityNodeInfo>() {
                            public boolean matches(AccessibilityNodeInfo node) {
                                checkCurrent();
                                if (!node.isVisibleToUser() || !nodeMatches(node, query)) return false;
                                Rect bounds = new Rect(); node.getBoundsInScreen(bounds);
                                if (bounds.isEmpty() || !snapshot.actionableRegion.contains(bounds.centerX(), bounds.centerY()))
                                    throw new IllegalStateException("occluded predicate");
                                return true;
                            }
                            public int childCount(AccessibilityNodeInfo node) { return node.getChildCount(); }
                            public AccessibilityNodeInfo child(AccessibilityNodeInfo node, int index) { return node.getChild(index); }
                            public void recycle(AccessibilityNodeInfo node) { node.recycle(); }
                        });
                        synchronized (uiTreeStateLock) { if (uiEventSeq != begin) return ConditionalWorkflow.Presence.UNKNOWN; }
                        return presence;
                    } finally { snapshot.root.recycle(); }
                }
                public ConditionalWorkflow.ActionResult act(ConditionalWorkflow.Target target, ConditionalWorkflow.Action action) {
                    boolean prior = requestMutationAccepted.get();
                    requestMutationAccepted.set(false);
                    try {
                        org.json.JSONObject params = new org.json.JSONObject(action.paramsJson);
                        params.put("package", target.packageName); params.put("windowId", target.windowId); params.put("displayId", target.displayId);
                        org.json.JSONObject frame = new org.json.JSONObject(); frame.put("params", params);
                        WsCallResult result = executeWsCallInContext(session, "workflow-step", action.op, frame.toString());
                        return new ConditionalWorkflow.ActionResult(result.ok,
                                requestMutationAccepted.get() || "unknown".equals(result.outcome), result.code);
                    } catch (ControlOwnership.Unavailable unavailable) {
                        return new ConditionalWorkflow.ActionResult(false, requestMutationAccepted.get(), unavailable.code);
                    } catch (OperationFailure failure) {
                        return new ConditionalWorkflow.ActionResult(false,
                                requestMutationAccepted.get() || "unknown".equals(failure.outcome), failure.code);
                    } catch (org.json.JSONException invalid) {
                        return new ConditionalWorkflow.ActionResult(false, false, "workflow_invalid");
                    } catch (RuntimeException failure) {
                        return new ConditionalWorkflow.ActionResult(false, requestMutationAccepted.get(), "op_failed");
                    } finally { requestMutationAccepted.set(prior || requestMutationAccepted.get());requestAssistanceEpoch.remove(); }
                }
            };
            return WsCallResult.workflow(id, new ConditionalWorkflow(plan, adapter).run(), elapsed(started));
        } finally {
            requestAssistanceEpoch.remove();
            if (previousTarget == null) requestWorkflowTarget.remove(); else requestWorkflowTarget.set(previousTarget);
            if (previousDeadline == null) requestDeadline.remove(); else requestDeadline.set(previousDeadline);
        }
    }

    private org.json.JSONObject semanticObservation(ConditionalWorkflow.Selector selector) throws org.json.JSONException {
        checkControl();long begin;synchronized(uiTreeStateLock){begin=uiEventSeq;}
        TargetSnapshot snapshot=resolveTarget(OperationTargetConstraint.none(),true);
        if(snapshot==null)throw new OperationFailure("tree_unavailable",409,"not_applied");
        final org.json.JSONObject[] selected={null};
        try {
            SearchOptions query=new SearchOptions(selector.text.toLowerCase(Locale.ROOT),true,selector.field,false,true);
            ConditionalWorkflow.Presence presence=WorkflowPredicateProbe.probe(snapshot.root,new WorkflowPredicateProbe.Access<AccessibilityNodeInfo>() {
                public boolean matches(AccessibilityNodeInfo node) {
                    checkControl();
                    if(!node.isVisibleToUser()||!nodeMatches(node,query))return false;
                    Rect bounds=new Rect();node.getBoundsInScreen(bounds);
                    if(!node.isEnabled()||bounds.isEmpty()||!snapshot.actionableRegion.contains(bounds.centerX(),bounds.centerY()))
                        throw new IllegalStateException("unavailable candidate");
                    try {
                        org.json.JSONObject value=semanticNode(node);
                        org.json.JSONArray ancestors=new org.json.JSONArray(),children=new org.json.JSONArray();
                        boolean clickable=node.isClickable();AccessibilityNodeInfo parent=node.getParent();
                        for(int i=0;parent!=null;i++) {
                            AccessibilityNodeInfo current=parent;parent=null;
                            try {
                                if(i>=8||!current.isEnabled())throw new IllegalStateException("incomplete ancestry");
                                ancestors.put(semanticNode(current));clickable|=current.isClickable();parent=current.getParent();
                            } finally {current.recycle();}
                        }
                        if(!clickable)throw new IllegalStateException("not actionable");
                        int count=node.getChildCount();
                        if(count>8)throw new IllegalStateException("candidate subtree too large");
                        for(int i=0;i<count;i++) {
                            AccessibilityNodeInfo child=node.getChild(i);
                            if(child==null)throw new IllegalStateException("incomplete candidate");
                            try{children.put(semanticNode(child));}finally{child.recycle();}
                        }
                        value.put("ancestors",ancestors);value.put("children",children);selected[0]=value;
                    }catch(org.json.JSONException invalid){throw new IllegalStateException(invalid);}
                    return true;
                }
                public int childCount(AccessibilityNodeInfo node){return node.getChildCount();}
                public AccessibilityNodeInfo child(AccessibilityNodeInfo node,int index){return node.getChild(index);}
                public void recycle(AccessibilityNodeInfo node){node.recycle();}
            });
            synchronized(uiTreeStateLock){if(uiEventSeq!=begin)throw new OperationFailure("workflow_semantic_changed",409,"not_applied");}
            if(presence!=ConditionalWorkflow.Presence.PRESENT||selected[0]==null)
                throw new OperationFailure("workflow_needs_agent",409,"not_applied");
            checkControl();return new org.json.JSONObject().put("candidate",selected[0]);
        } finally {snapshot.root.recycle();}
    }

    private static org.json.JSONObject semanticNode(AccessibilityNodeInfo node) throws org.json.JSONException {
        Rect bounds=new Rect();node.getBoundsInScreen(bounds);
        return new org.json.JSONObject().put("text",semanticText(str(node.getText())))
                .put("description",semanticText(str(node.getContentDescription())))
                .put("viewId",semanticText(str(node.getViewIdResourceName())))
                .put("enabled",node.isEnabled()).put("clickable",node.isClickable()).put("bounds",boundsString(bounds));
    }
    private static String semanticText(String value) {
        if(value.codePointCount(0,value.length())>128)throw new IllegalStateException("semantic context exceeds text budget");
        return value;
    }

    private SensitiveTreeInspector.Result inspectSensitiveRoot(AccessibilityNodeInfo root) {
        if (root == null) return SensitiveTreeInspector.Result.UNKNOWN;
        if (Build.VERSION.SDK_INT < 34) return SensitiveTreeInspector.Result.CLEAR;
        return SensitiveTreeInspector.inspect(root, new SensitiveTreeInspector.Access<AccessibilityNodeInfo>() {
            public boolean sensitive(AccessibilityNodeInfo node) { return node.isAccessibilityDataSensitive(); }
            public int childCount(AccessibilityNodeInfo node) { return node.getChildCount(); }
            public AccessibilityNodeInfo child(AccessibilityNodeInfo node, int index) { return node.getChild(index); }
            public void recycle(AccessibilityNodeInfo node) { node.recycle(); }
        }, 2000, 50);
    }

    private SensitiveTreeInspector.Result requireRootAccess(AccessibilityNodeInfo root) {
        requireWorkflowRoot(root);
        String token = requestBearerToken.get();
        if (token == null || token.isEmpty()) return null;
        requireScope(token, BearerTokenManager.SCOPE_CONTROL, "control_permission_required");
        if (tokens().hasActiveScope(token, BearerTokenManager.SCOPE_SENSITIVE_UI_CONTROL)) {
            requestSensitiveGrant.set(true);
            return null;
        }
        SensitiveTreeInspector.Result inspection = inspectSensitiveRoot(root);
        if (!SensitiveUiAccessPolicy.allows(inspection, true, false))
            throw new OperationFailure("sensitive_ui_permission_required", 403, "not_applied");
        return inspection;
    }

    private void requireUsedSensitiveGrant() {
        if (requestSensitiveGrant.get()) requireScope(requestBearerToken.get(),
                BearerTokenManager.SCOPE_SENSITIVE_UI_CONTROL, "sensitive_ui_permission_required");
    }

    private void requireScope(String token, String scope, String code) {
        if (token == null || token.isEmpty()) return;
        if (tokens().hasActiveScope(token, scope)) return;
        BearerTokenManager.Verification verification = tokens().verify(token, "authorization");
        if (!verification.ok) throw new OperationFailure(verification.revoked ? "auth_revoked" : "auth_invalid", 401, "not_applied");
        if (!verification.record.hasScope(scope)) throw new OperationFailure(code, 403, "not_applied");
    }

    private boolean mayReceiveSensitiveUi(String token) {
        boolean pairedClient = token != null && !token.isEmpty();
        boolean hasSensitiveScope = pairedClient
                && tokens().hasActiveScope(token, BearerTokenManager.SCOPE_SENSITIVE_UI_CONTROL);
        return SensitiveUiAccessPolicy.allows(true, pairedClient, hasSensitiveScope);
    }

    private WsCallResult executeWsTermux(String id, String paramsJson, long started) {
        Map<String, String> params = parseJsonObject(paramsJson);
        String commandPath = params.getOrDefault("commandPath", params.getOrDefault("command", ""));
        List<String> arguments = extractJsonStringArray(paramsJson, "arguments");
        long timeoutMs = longParam(params, "timeout", 30_000L);
        TermuxCommandBridge.Request request = new TermuxCommandBridge.Request(
                commandPath,
                arguments,
                params.getOrDefault("workdir", ""),
                params.getOrDefault("stdin", ""),
                timeoutMs);
        checkControl();
        java.util.concurrent.atomic.AtomicReference<RuntimeException> dispatchFailure =
                new java.util.concurrent.atomic.AtomicReference<>();
        TermuxCommandBridge.ExecutionResult result = TermuxCommandBridge.execute(this, request,
                command -> {
                    try { return controlledDispatch(() -> startService(command)); }
                    catch (ControlOwnership.Unavailable | OperationFailure e) {
                        dispatchFailure.set(e);
                        throw e;
                    }
                });
        if (dispatchFailure.get() != null) throw dispatchFailure.get();
        String outcome = result.ok ? "completed"
                : requestMutationAccepted.get() || "termux_start_failed".equals(result.code) ? "unknown" : "not_applied";
        String body = result.toJson();
        return WsCallResult.ok(id, body.substring(0, body.length() - 1)
                + ",\"outcome\":\"" + outcome + "\"}", elapsed(started));
    }

    private WsCallResult executeUiObserve(String id, Map<String, String> params, long started) {
        int maxAttempts = Math.max(1, Math.min(5, intParam(params, "maxAttempts", 3)));
        String observationId = UUID.randomUUID().toString();
        UiTreeSnapshot tree = null;
        ScreenshotCapture screenshotCapture = null;
        long beginEventSeq = 0L;
        long endEventSeq = 0L;
        long beginElapsedRealtimeMs = 0L;
        long endElapsedRealtimeMs = 0L;
        int attempt = 0;
        boolean stable = false;
        for (attempt = 1; attempt <= maxAttempts; attempt++) {
            beginElapsedRealtimeMs = SystemClock.elapsedRealtime();
            synchronized (uiTreeStateLock) {
                beginEventSeq = uiEventSeq;
            }
            tree = captureUiTreeSnapshot("observe", "", params);
            if (tree == null || !tree.ok()) {
                return WsCallResult.error(id, tree == null ? "tree_unavailable" : tree.errorCode,
                        "UI tree unavailable", elapsed(started));
            }
            screenshotCapture = captureScreenshot(params);
            endElapsedRealtimeMs = SystemClock.elapsedRealtime();
            synchronized (uiTreeStateLock) {
                endEventSeq = uiEventSeq;
            }
            if (screenshotCapture.bytes == null) {
                String code = screenshotCapture.error == null ? "capture_failed" : screenshotCapture.error;
                return WsCallResult.error(id, code, code, elapsed(started));
            }
            stable = beginEventSeq == endEventSeq
                    && tree.captureBeginEventSeq == tree.captureEndEventSeq;
            if (stable) break;
        }
        String unstableReason = stable ? "" : "relevant_event_during_capture";
        String result = "{\"ok\":true,\"observation\":{\"observationId\":\"" + escape(observationId) +
                "\",\"serviceEpoch\":\"" + escape(serviceEpoch) +
                "\",\"attempt\":" + Math.min(attempt, maxAttempts) + ",\"maxAttempts\":" + maxAttempts +
                ",\"stable\":" + stable + ",\"unstableReason\":\"" + escape(unstableReason) +
                "\",\"beginEventSeq\":" + beginEventSeq + ",\"endEventSeq\":" + endEventSeq +
                ",\"beginElapsedRealtimeMs\":" + beginElapsedRealtimeMs +
                ",\"endElapsedRealtimeMs\":" + endElapsedRealtimeMs + "},\"tree\":" + tree.toObservationTreeJson() +
                ",\"screenshot\":{\"contentType\":\"image/png\",\"encoding\":\"base64\",\"byteLength\":" +
                screenshotCapture.bytes.length + ",\"data\":\"" + Base64.getEncoder().encodeToString(screenshotCapture.bytes) +
                "\",\"captureTimestampElapsedRealtimeMs\":" + screenshotCapture.timestampElapsedRealtimeMs +
                ",\"captureBeginElapsedRealtimeMs\":" + screenshotCapture.beginElapsedRealtimeMs +
                ",\"captureEndElapsedRealtimeMs\":" + screenshotCapture.endElapsedRealtimeMs +
                ",\"coordinates\":" + screenshotCapture.coordinateJson() + "}}";
        return WsCallResult.ok(id, result, elapsed(started));
    }

    private void scheduleDirtyUiEvent(long eventSeq, long eventElapsedRealtimeMs) {
        if (!running) return;
        try {
            uiTreeExecutor.execute(() -> {
                if (!running) return;
                List<WsSession> sessions;
                synchronized (wsSessionsLock) {
                    sessions = new ArrayList<>(wsSessions);
                }
                String eventJson = "{\"type\":\"event\",\"event\":\"ui.dirty\",\"serviceEpoch\":\"" +
                        escape(serviceEpoch) + "\",\"eventSeq\":" + eventSeq +
                        ",\"eventElapsedRealtimeMs\":" + eventElapsedRealtimeMs + "}";
                for (WsSession session : sessions) {
                    if (!mayReceiveUi(session)) continue;
                    try {
                        synchronized (session.writeLock) {
                            if (!mayReceiveUi(session) || eventSeq <= session.lastDirtySentSeq) continue;
                            session.sendText(eventJson);
                            session.lastDirtySentSeq = Math.max(session.lastDirtySentSeq, eventSeq);
                        }
                    } catch (IOException ignored) {
                        removeWsSession(session);
                    }
                }
            });
        } catch (RuntimeException ignored) {
            // The executor may be shutting down with the service.
        }
    }

    private void markSessionsUiDirty(long eventSeq, long eventElapsedRealtimeMs) {
        long listWaitStartedNanos = System.nanoTime();
        synchronized (wsSessionsLock) {
            performanceMetrics.recordSessionListLockWait(System.nanoTime() - listWaitStartedNanos);
            for (WsSession session : wsSessions) {
                long writeWaitStartedNanos = System.nanoTime();
                synchronized (session.writeLock) {
                    performanceMetrics.recordSessionWriteLockWait(System.nanoTime() - writeWaitStartedNanos);
                    session.latestRelevantEventSeq = Math.max(session.latestRelevantEventSeq, eventSeq);
                    session.latestRelevantEventElapsedRealtimeMs = eventElapsedRealtimeMs;
                }
            }
        }
    }

    private boolean mayReceiveUi(WsSession session) {
        return !controlOwnership.stopped() && session != null && session.authenticated && !session.closed
                && (session.sessionToken.isEmpty() || tokens().hasActiveScope(session.sessionToken, BearerTokenManager.SCOPE_CONTROL));
    }

    private void sendUnstableTimeoutConclusion(WsSession session, String actionId) throws IOException {
        synchronized (session.writeLock) {
            if (!mayReceiveUi(session)) return;
            if (session.lastDirtySentSeq < session.latestRelevantEventSeq) {
                session.sendText("{\"type\":\"event\",\"event\":\"ui.dirty\",\"serviceEpoch\":\"" +
                        escape(serviceEpoch) + "\",\"eventSeq\":" + session.latestRelevantEventSeq +
                        ",\"eventElapsedRealtimeMs\":" + session.latestRelevantEventElapsedRealtimeMs + "}");
                session.lastDirtySentSeq = session.latestRelevantEventSeq;
            }
            session.sendText("{\"type\":\"event\",\"event\":\"ui.tree\",\"serviceEpoch\":\"" +
                    escape(serviceEpoch) + "\",\"eventSeq\":" + session.latestRelevantEventSeq +
                    ",\"eventElapsedRealtimeMs\":" + session.latestRelevantEventElapsedRealtimeMs +
                    ",\"actionId\":\"" + escape(actionId) +
                    "\",\"reason\":\"after_action_timeout\",\"settled\":false,\"timedOut\":true," +
                    "\"ok\":false,\"code\":\"ui_unstable\"}");
        }
    }

    private static String actionIdFor(Map<String, String> message, String fallback) {
        if (message != null) {
            String actionId = message.get("actionId");
            if (actionId != null && !actionId.isEmpty()) {
                return actionId;
            }
        }
        return fallback == null ? "" : fallback;
    }

    private static String displaySummary(String json) {
        String displayJson = extractJsonMemberObject(json, "display");
        return parseJsonObject(displayJson).getOrDefault("summary", "");
    }

    private void schedulePostActionBurst(WsSession session, WsCallResult result, WsOperation.OperationSpec spec, String actionId) {
        if (result == null || !result.ok || spec == null || !shouldPushTree(spec)) return;
        schedulePostActionBurst(session, "after_action", actionId);
    }

    private boolean shouldPushTree(WsOperation.OperationSpec spec) {
        return WsOperation.OP_UI_CLICK.equals(spec.op)
                || WsOperation.OP_UI_SET_TEXT.equals(spec.op)
                || WsOperation.OP_UI_TAP.equals(spec.op)
                || WsOperation.OP_UI_SWIPE.equals(spec.op)
                || WsOperation.OP_UI_SCROLL.equals(spec.op)
                || WsOperation.OP_UI_SCROLL_UNTIL.equals(spec.op)
                || WsOperation.OP_APP_LAUNCH.equals(spec.op)
                || WsOperation.OP_APP_OPEN_URI.equals(spec.op)
                || WsOperation.OP_APP_START.equals(spec.op)
                || WsOperation.OP_GLOBAL_BACK.equals(spec.op)
                || WsOperation.OP_GLOBAL_HOME.equals(spec.op);
    }

    private static boolean isUserVisibleObservation(String op) {
        return WsOperation.OP_UI_TREE.equals(op)
                || WsOperation.OP_UI_OBSERVE.equals(op)
                || WsOperation.OP_UI_FIND.equals(op)
                || WsOperation.OP_UI_WAIT.equals(op)
                || WsOperation.OP_SCREEN_SCREENSHOT.equals(op);
    }

    private void sendTreeEvent(WsSession session, String reason, String actionId, boolean settled, boolean suppressDuplicate, boolean forceSend) throws IOException {
        UiTreeSnapshot snapshot = captureUiTreeSnapshot(reason, actionId);
        if (snapshot == null) {
            return;
        }
        sendTreeSnapshot(session, snapshot, settled, false, suppressDuplicate, forceSend);
    }

    private boolean sendTreeSnapshot(WsSession session, UiTreeSnapshot snapshot, boolean settled, boolean timedOut,
                                     boolean suppressDuplicate, boolean forceSend) throws IOException {
        if (controlOwnership.stopped()) return false;
        if (session != null && (!session.authenticated || session.closed
                || (!session.sessionToken.isEmpty() && !tokens().hasActiveScope(
                        session.sessionToken, BearerTokenManager.SCOPE_CONTROL)))) return false;
        if (snapshot == null) {
            return false;
        }
        if (!snapshot.ok()) {
            if (session != null) {
                session.sendText(snapshot.errorJson(settled, timedOut));
            }
            return true;
        }
        if (snapshot.sensitiveUi && session != null && !mayReceiveSensitiveUi(session.sessionToken)) {
            return false;
        }
        if (session != null) {
            synchronized (session.writeLock) {
                if (session.closed || !session.authenticated
                        || (!session.sessionToken.isEmpty() && !tokens().hasActiveScope(
                                session.sessionToken, BearerTokenManager.SCOPE_CONTROL))
                        || (snapshot.sensitiveUi && !mayReceiveSensitiveUi(session.sessionToken))) return false;
                boolean changed = !snapshot.treeDigest.equals(session.lastTreeDigest);
                if (suppressDuplicate && !changed && !forceSend) {
                    return false;
                }
                if (snapshot.captureEndEventSeq < session.latestRelevantEventSeq
                        || snapshot.captureEndEventSeq > session.lastDirtySentSeq) {
                    return false;
                }
                session.sendText(snapshot.toEventJson(settled, timedOut, changed));
                session.lastTreeDigest = snapshot.treeDigest;
            }
        }
        return true;
    }

    private void schedulePostActionBurst(WsSession session, String reason, String actionId) {
        if (session == null || !session.authenticated || session.closed || !running) {
            return;
        }
        String resolvedActionId = actionId == null || actionId.isEmpty() ? nextActionId() : actionId;
        String baselineDigest = session.lastTreeDigest;
        ActionBurst burst = new ActionBurst(this, session, resolvedActionId, reason, baselineDigest);
        uiTreeExecutor.schedule(burst, ACTION_TREE_INITIAL_DELAY_MS, TimeUnit.MILLISECONDS);
    }

    private static final class ActionBurst implements Runnable {
        private final HenyoAccessibilityService service;
        private final WsSession session;
        private final String actionId;
        private final String reason;
        private final String baselineDigest;
        private final long deadlineElapsedRealtimeMs;
        private boolean finished;
        private int delayIndex;
        private String lastSentDigest;
        private String previousCaptureDigest = "";
        private int matchingCaptureCount;
        private int deadlineRetryCount;
        private static final int MAX_DEADLINE_RETRIES = 5;

        ActionBurst(HenyoAccessibilityService service, WsSession session, String actionId, String reason, String baselineDigest) {
            this.service = service;
            this.session = session;
            this.actionId = actionId == null ? "" : actionId;
            this.reason = reason == null ? "after_action" : reason;
            this.baselineDigest = baselineDigest == null ? "" : baselineDigest;
            this.deadlineElapsedRealtimeMs = SystemClock.elapsedRealtime() + ACTION_TREE_SETTLE_WINDOW_MS;
            this.lastSentDigest = this.baselineDigest;
        }

        private void scheduleNext(long requestedDelayMs) {
            long now = SystemClock.elapsedRealtime();
            long remaining = deadlineElapsedRealtimeMs - now;
            if (remaining <= 0L) {
                service.uiTreeExecutor.execute(this);
                return;
            }
            long delayMs = Math.max(1L, Math.min(requestedDelayMs, remaining));
            service.uiTreeExecutor.schedule(this, delayMs, TimeUnit.MILLISECONDS);
        }

        @Override
        public void run() {
            if (!service.running || session == null || session.closed || !session.authenticated) {
                return;
            }
            if (finished) return;
            long now = SystemClock.elapsedRealtime();
            boolean finalTick = now >= deadlineElapsedRealtimeMs;
            UiTreeSnapshot snapshot = service.captureUiTreeSnapshot(finalTick ? "after_action_timeout" : reason, actionId);
            if (snapshot == null) {
                if (!finalTick) {
                    scheduleNext(nextBurstDelay());
                }
                return;
            }
            try {
                if (!snapshot.ok()) {
                    if (finalTick) {
                        finished = true;
                        service.sendTreeSnapshot(session, snapshot, false, true, false, true);
                    } else {
                        scheduleNext(nextBurstDelay());
                    }
                    return;
                }
                boolean crossedByEvent = snapshot.captureBeginEventSeq != snapshot.captureEndEventSeq;
                if (!crossedByEvent && snapshot.treeDigest.equals(previousCaptureDigest)) {
                    matchingCaptureCount++;
                } else {
                    previousCaptureDigest = snapshot.treeDigest;
                    matchingCaptureCount = 1;
                }
                long lastRelevant;
                long currentEventSeq;
                synchronized (service.uiTreeStateLock) {
                    lastRelevant = service.lastRelevantUiEventAt;
                    currentEventSeq = service.uiEventSeq;
                }
                boolean quiet = snapshot.captureEndElapsedRealtimeMs - lastRelevant >= ACTION_TREE_QUIET_WINDOW_MS;
                boolean stable = !crossedByEvent && currentEventSeq == snapshot.captureEndEventSeq
                        && quiet && matchingCaptureCount >= ACTION_TREE_MATCHING_DIGESTS;
                boolean changed = !snapshot.treeDigest.equals(lastSentDigest);
                if (finalTick) {
                    boolean sent = service.sendTreeSnapshot(session, snapshot, false, true, true, true);
                    if (sent) {
                        finished = true;
                        lastSentDigest = snapshot.treeDigest;
                    } else if (deadlineRetryCount++ < MAX_DEADLINE_RETRIES) {
                        service.uiTreeExecutor.schedule(this, 25L, TimeUnit.MILLISECONDS);
                    } else {
                        service.sendUnstableTimeoutConclusion(session, actionId);
                        finished = true;
                    }
                } else if (stable) {
                    boolean sent = service.sendTreeSnapshot(session, snapshot, true, false, true, true);
                    if (sent) {
                        finished = true;
                        lastSentDigest = snapshot.treeDigest;
                    }
                } else if (changed) {
                    if (service.sendTreeSnapshot(session, snapshot, false, false, true, false)) {
                        lastSentDigest = snapshot.treeDigest;
                    }
                }
            } catch (IOException ignored) {
                return;
            }
            if (!finalTick && !finished) {
                scheduleNext(nextBurstDelay());
            }
        }

        private long nextBurstDelay() {
            switch (delayIndex++) {
                case 0:
                    return 400L;
                case 1:
                    return 600L;
                case 2:
                    return 800L;
                default:
                    return ACTION_TREE_MAX_DELAY_MS;
            }
        }
    }

    private void scheduleMajorUiTreePush() {
        synchronized (uiTreeScheduleLock) {
            if (pendingMajorTreePush != null) {
                pendingMajorTreePush.cancel(false);
            }
            pendingMajorTreePush = uiTreeExecutor.schedule(this::pushMajorUiTreeSnapshot, MAJOR_TREE_DEBOUNCE_MS, TimeUnit.MILLISECONDS);
        }
    }

    private void pushMajorUiTreeSnapshot() {
        if (!running) {
            return;
        }
        synchronized (uiTreeScheduleLock) {
            pendingMajorTreePush = null;
        }
        List<WsSession> sessions;
        synchronized (wsSessionsLock) {
            sessions = new ArrayList<>(wsSessions);
        }
        if (sessions.isEmpty()) {
            return;
        }
        UiTreeSnapshot snapshot = captureUiTreeSnapshot("major_change", "");
        if (snapshot == null || !snapshot.ok()) {
            return;
        }
        for (WsSession session : sessions) {
            if (!session.authenticated || session.closed) {
                continue;
            }
            try {
                sendTreeSnapshot(session, snapshot, false, false, true, false);
            } catch (IOException ignored) {
                removeWsSession(session);
            }
        }
    }

    private UiTreeSnapshot captureUiTreeSnapshot(String reason, String actionId) {
        return captureUiTreeSnapshot(reason, actionId, null);
    }

    private UiTreeSnapshot captureUiTreeSnapshot(String reason, String actionId, Map<String, String> requestedParams) {
        long captureBeginEventSeq;
        long captureBeginElapsedRealtimeMs = SystemClock.elapsedRealtime();
        synchronized (uiTreeStateLock) {
            captureBeginEventSeq = uiEventSeq;
        }
        Map<String, String> params = new HashMap<>();
        params.put("maxDepth", "12");
        params.put("maxNodes", "1200");
        params.put("redact", "false");
        if (requestedParams != null) {
            for (String key : new String[]{"maxDepth", "maxNodes", "onlyTextNodes", "redact",
                    "package", "windowId", "displayId"}) {
                String value = requestedParams.get(key);
                if (value != null && !value.isEmpty()) params.put(key, value);
            }
        }
        UiTreeRead read = readUiTree(params, true);
        Response tree = read.tree;
        Response current = read.current;
        boolean sensitiveUi = read.sensitive;
        long version;
        long captureEndEventSeq;
        long captureEndElapsedRealtimeMs = SystemClock.elapsedRealtime();
        synchronized (uiTreeStateLock) {
            version = ++treeVersion;
            captureEndEventSeq = uiEventSeq;
        }
        String capturedAt = PairingSessionManager.instant(System.currentTimeMillis());
        if (!tree.status.startsWith("200 ")) {
            return UiTreeSnapshot.error(version, captureBeginEventSeq, captureEndEventSeq,
                    captureBeginElapsedRealtimeMs, captureEndElapsedRealtimeMs, capturedAt, reason, "tree_unavailable",
                    serviceEpoch, sensitiveUi);
        }
        String currentJson = current != null && current.status.startsWith("200 ")
                ? new String(current.body, StandardCharsets.UTF_8)
                : "{}";
        String treeBody = new String(tree.body, StandardCharsets.UTF_8);
        Map<String, String> treeMeta = parseJsonObject(treeBody);
        if (boolParam(treeMeta, "truncated", false)) {
            return UiTreeSnapshot.error(version, captureBeginEventSeq, captureEndEventSeq,
                    captureBeginElapsedRealtimeMs, captureEndElapsedRealtimeMs, capturedAt, reason, "tree_too_large",
                    serviceEpoch, sensitiveUi);
        }
        String treeJson = stripJsonObjectFields(treeBody, "ok");
        String currentJsonForDigest = stripJsonObjectFields(currentJson, "ok");
        String treeJsonForDigest = treeJson;
        String treeDigest = digest(currentJsonForDigest + "|" + treeJsonForDigest);
        return UiTreeSnapshot.success(version, captureBeginEventSeq, captureEndEventSeq,
                captureBeginElapsedRealtimeMs, captureEndElapsedRealtimeMs, capturedAt, reason, actionId,
                currentJson, treeJson, treeDigest, serviceEpoch, sensitiveUi);
    }

    private synchronized String nextActionId() {
        actionSeq++;
        return "action-" + actionSeq;
    }

    private static final class WsFirstByteTimeout extends SocketTimeoutException {}

    private WebSocketProtocol.DecodedFrame readWsFrame(Socket socket, InputStream in, long idleDeadlineMs) throws IOException {
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        // Every byte in the frame shares the same absolute control-idle
        // deadline. A client cannot keep a session alive by dribbling a partial
        // header or payload, and each byte read does not restart the 60s clock.
        int first;
        try { first = readRequiredByteBefore(socket, in, idleDeadlineMs); }
        catch (SocketTimeoutException idle) { throw new WsFirstByteTimeout(); }
        int second = readRequiredByteBefore(socket, in, idleDeadlineMs);
        frame.write(first);
        frame.write(second);
        int lengthCode = second & 0x7f;
        int extraLengthBytes = lengthCode == 126 ? 2 : (lengthCode == 127 ? 8 : 0);
        for (int i = 0; i < extraLengthBytes; i++) {
            frame.write(readRequiredByteBefore(socket, in, idleDeadlineMs));
        }
        if ((second & 0x80) != 0) {
            for (int i = 0; i < 4; i++) {
                frame.write(readRequiredByteBefore(socket, in, idleDeadlineMs));
            }
        }
        long payloadLength = lengthCode;
        byte[] bytes = frame.toByteArray();
        if (lengthCode == 126) {
            payloadLength = ((bytes[2] & 0xffL) << 8) | (bytes[3] & 0xffL);
        } else if (lengthCode == 127) {
            payloadLength = 0;
            for (int i = 2; i < 10; i++) payloadLength = (payloadLength << 8) | (bytes[i] & 0xffL);
        }
        if (payloadLength > 65536L) throw new WebSocketProtocol.WebSocketProtocolException("frame payload exceeds limit");
        for (long i = 0; i < payloadLength; i++) {
            frame.write(readRequiredByteBefore(socket, in, idleDeadlineMs));
        }
        return WebSocketProtocol.decodeFrame(frame.toByteArray(), true, 65536);
    }

    private static int readRequiredByteBefore(Socket socket, InputStream in, long deadlineMs) throws IOException {
        long now = SystemClock.elapsedRealtime();
        if (WebSocketSessionPolicy.deadlineReached(deadlineMs, now)) {
            throw new SocketTimeoutException("control idle deadline exceeded");
        }
        socket.setSoTimeout(WebSocketSessionPolicy.readTimeoutUntilDeadlineMs(deadlineMs, now));
        int value = readRequiredByte(in);
        if (WebSocketSessionPolicy.deadlineReached(deadlineMs, SystemClock.elapsedRealtime())) {
            throw new SocketTimeoutException("control idle deadline exceeded");
        }
        return value;
    }

    private static int readRequiredByte(InputStream in) throws IOException {
        int value = in.read();
        if (value < 0) throw new IOException("unexpected EOF");
        return value;
    }

    private static void sendWs(OutputStream out, String json) throws IOException {
        out.write(WebSocketProtocol.encodeTextFrame(json));
        out.flush();
    }

    private static void sendWsError(WsSession session, String id, String code, String message) throws IOException {
        session.sendText("{\"type\":\"error\",\"id\":\"" + escape(id == null ? "" : id) + "\",\"ok\":false,\"code\":\"" +
                escape(code) + "\",\"message\":\"" + escape(message) + "\",\"outcome\":\"not_applied\"}");
    }

    private static boolean headerContains(String value, String needle) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(needle.toLowerCase(Locale.ROOT));
    }

    private static String pathOnly(String target) {
        int q = target.indexOf('?');
        return q >= 0 ? target.substring(0, q) : target;
    }

    private Response route(String method, String target, String body) {
        String path = target;
        String query = "";
        int q = target.indexOf('?');
        if (q >= 0) {
            path = target.substring(0, q);
            query = target.substring(q + 1);
        }
        Map<String, String> params = parseQuery(query);

        if (path.startsWith("/v1/")) return routeV1(method, path, params, body);
        requireRouteScope(path);

        if ("/health".equals(path)) return health();
        if ("/ui/tree".equals(path)) return uiTree(params);
        if ("/ui/find-text".equals(path)) return findTextResponse(params);
        if ("/ui/click-text".equals(path)) return serializedControl(() -> clickText(params));
        if ("/ui/wait-text".equals(path)) return waitText(params, false);
        if ("/ui/wait-gone-text".equals(path)) return waitText(params, true);
        if ("/ui/set-text".equals(path)) return serializedControl(() -> setText(params));
        if ("/ui/tap".equals(path)) return serializedControl(() -> tapResponse(params));
        if ("/ui/swipe".equals(path)) return serializedControl(() -> swipeResponse(params));
        if ("/ui/scroll".equals(path)) return serializedControl(() -> scroll(params));
        if ("/ui/scroll-until-text".equals(path)) return serializedControl(() -> scrollUntilText(params));
        if ("/app/launch".equals(path)) return appLaunch(params);
        if ("/app/start".equals(path)) return appStart(params);
        if ("/app/current".equals(path)) return appCurrent(params);
        if ("/global/back".equals(path)) return serializedControl(() -> {
            showBackGesture();
            return json(200, "{\"ok\":" + controlledGlobalAction(GLOBAL_ACTION_BACK) + "}");
        });
        if ("/global/home".equals(path)) return json(200, "{\"ok\":" + controlledGlobalAction(GLOBAL_ACTION_HOME) + "}");
        return json(404, "{\"ok\":false,\"error\":\"not_found\"}");
    }

    private void requireRouteScope(String path) {
        String token = requestBearerToken.get();
        if (BearerAuthPolicy.requiresControlScope(path))
            requireScope(token, BearerTokenManager.SCOPE_CONTROL, "control_permission_required");
        if ((path.equals("/v1/auth/tokens") || path.startsWith("/v1/auth/tokens/"))
                && !path.equals("/v1/auth/tokens/local") && !path.equals("/v1/auth/tokens/import-local"))
            requireScope(token, BearerTokenManager.SCOPE_TOKEN_MANAGEMENT, "token_management_permission_required");
    }

    private Response routeV1(String method, String path, Map<String, String> queryParams, String body) {
        requireRouteScope(path);
        if ("/v1/delivery".equals(path)) {
            String token = requestBearerToken.get();
            if (token == null || token.isEmpty()) return authError("auth_required");
            requireScope(token, BearerTokenManager.SCOPE_DELIVERY, "delivery_permission_required");
            if ("GET".equals(method)) return json(200, Delivery.status(this).toString());
            if (!"POST".equals(method)) return json(400, "{\"ok\":false,\"error\":\"bad_method\"}");
            org.json.JSONObject result = Delivery.receive(this, body, () -> {
                checkControl();
                requireScope(token, BearerTokenManager.SCOPE_DELIVERY, "delivery_permission_required");
            });
            return json(result.optBoolean("ok") ? 200 : 400, result.toString());
        }
        if ("GET".equals(method) && "/v1/remote/access".equals(path)) return remoteAccessStatus();
        if ("PUT".equals(method) && "/v1/remote/access".equals(path)) return remoteAccessUpdate(body);
        if ("GET".equals(method) && "/v1/remote/pairing".equals(path)) return pairingStatus();
        if ("POST".equals(method) && "/v1/remote/pairing".equals(path)) return pairingStart(body);
        if ("DELETE".equals(method) && "/v1/remote/pairing".equals(path)) return pairingCancel();
        if ("POST".equals(method) && "/v1/auth/tokens/local".equals(path)) return localTokenCreate(body);
        if ("POST".equals(method) && "/v1/auth/tokens/import-local".equals(path)) return localTokenImport(body);

        Map<String, String> params = parseJsonObject(body);
        params.putAll(queryParams);
        if ("GET".equals(method) && "/v1/health".equals(path)) return health();
        if ("GET".equals(method) && "/v1/adb/wireless-endpoint".equals(path)) return adbWirelessEndpoint();
        if ("GET".equals(method) && "/v1/debug/performance".equals(path)) {
            return json(200, "{\"ok\":true,\"performance\":" + performanceMetrics.toJson() + "}");
        }
        if ("POST".equals(method) && "/v1/debug/performance/reset".equals(path)) {
            performanceMetrics.reset();
            return json(200, "{\"ok\":true,\"performance\":" + performanceMetrics.toJson() + "}");
        }
        if ("POST".equals(method) && "/v1/remote/pairing/register".equals(path)) return pairingRegister(params);
        if ("GET".equals(method) && "/v1/auth/tokens".equals(path)) return tokenList();
        if ("DELETE".equals(method) && path.startsWith("/v1/auth/tokens/")) return tokenRevoke(path.substring("/v1/auth/tokens/".length()));
        if ("GET".equals(method) && "/v1/app/current".equals(path)) return appCurrent(params);
        if ("GET".equals(method) && "/v1/ui/tree".equals(path)) return uiTree(params);
        if ("GET".equals(method) && "/v1/screen/screenshot".equals(path)) return screenshot(params);
        if ("POST".equals(method) && "/v1/ui/find".equals(path)) return findTextResponse(params);
        if ("POST".equals(method) && "/v1/ui/click".equals(path)) return serializedControl(() -> clickV1(params));
        if ("POST".equals(method) && "/v1/ui/set-text".equals(path)) return serializedControl(() -> setText(params));
        if ("POST".equals(method) && "/v1/ui/tap".equals(path)) return serializedControl(() -> tapResponse(params));
        if ("POST".equals(method) && "/v1/ui/swipe".equals(path)) return serializedControl(() -> swipeResponse(params));
        if ("POST".equals(method) && "/v1/ui/scroll".equals(path)) return serializedControl(() -> scroll(params));
        if ("POST".equals(method) && "/v1/ui/scroll-until".equals(path)) return serializedControl(() -> scrollUntilText(params));
        if ("POST".equals(method) && "/v1/ui/wait".equals(path)) return waitText(params, boolParam(params, "gone", false));
        if ("POST".equals(method) && "/v1/app/launch".equals(path)) return appLaunch(params);
        if ("POST".equals(method) && "/v1/app/start".equals(path)) return appStart(params);
        if ("POST".equals(method) && "/v1/global/back".equals(path)) return serializedControl(() -> {
            showBackGesture();
            return json(200, "{\"ok\":" + controlledGlobalAction(GLOBAL_ACTION_BACK) + "}");
        });
        if ("POST".equals(method) && "/v1/global/home".equals(path)) return json(200, "{\"ok\":" + controlledGlobalAction(GLOBAL_ACTION_HOME) + "}");
        return json(404, "{\"ok\":false,\"error\":\"not_found\"}");
    }

    private interface ControlResponse {
        Response run();
    }

    private Response serializedControl(ControlResponse operation) {
        boolean outerControlCall = !Thread.holdsLock(controlExecutionLock);
        long queuedAt = System.nanoTime();
        synchronized (controlExecutionLock) {
            if (outerControlCall) performanceMetrics.phases.record(PhaseTimings.Phase.REQUEST_QUEUE, System.nanoTime() - queuedAt);
            try {
                checkControl();
                if (outerControlCall) noteControlActivity("");
                return operation.run();
            } finally { if (outerControlCall) requestVisualCue.remove(); }
        }
    }

    private Response sourcePolicy(String method, String target, int sourceClass) {
        int endpointClass = endpointClass(method, target);
        if (sourceClass == SourceAccessFilter.SOURCE_DENIED) {
            return sourceDenied();
        }
        if (sourceClass == SourceAccessFilter.SOURCE_LOCALHOST) {
            return endpointClass == ENDPOINT_REMOTE_PAIRING ? sourceDenied() : null;
        }
        switch (endpointClass) {
            case ENDPOINT_LIMITED_HEALTH:
            case ENDPOINT_PAIRING_STATUS:
            case ENDPOINT_REMOTE_PAIRING:
            case ENDPOINT_AUTHENTICATED_CONTROL:
            case ENDPOINT_TOKEN_MANAGEMENT:
                return null;
            case ENDPOINT_LOCAL_ONLY_MANAGEMENT:
            case ENDPOINT_LOCAL_LEGACY:
            case ENDPOINT_UNKNOWN:
            default:
                return sourceDenied();
        }
    }

    private static int endpointClass(String method, String target) {
        String path = pathOnly(target);
        if ("GET".equals(method) && "/v1/health".equals(path)) return ENDPOINT_LIMITED_HEALTH;
        if ("GET".equals(method) && "/v1/remote/pairing".equals(path)) return ENDPOINT_PAIRING_STATUS;
        if (path.equals("/v1/remote/access") || path.equals("/v1/remote/pairing")) return ENDPOINT_LOCAL_ONLY_MANAGEMENT;
        if ("POST".equals(method) && "/v1/remote/pairing/register".equals(path)) return ENDPOINT_REMOTE_PAIRING;
        if ("POST".equals(method) && "/v1/auth/tokens/local".equals(path)) return ENDPOINT_LOCAL_ONLY_MANAGEMENT;
        if ("POST".equals(method) && "/v1/auth/tokens/import-local".equals(path)) return ENDPOINT_LOCAL_ONLY_MANAGEMENT;
        if (path.equals("/v1/auth/tokens") || path.startsWith("/v1/auth/tokens/")) return ENDPOINT_TOKEN_MANAGEMENT;
        if (path.equals("/v1/ws/control")) return ENDPOINT_AUTHENTICATED_CONTROL;
        if (path.equals("/v1/delivery")) return ENDPOINT_AUTHENTICATED_CONTROL;
        if (path.equals("/v1/adb/wireless-endpoint")) return ENDPOINT_AUTHENTICATED_CONTROL;
        if (path.startsWith("/v1/app/") || path.startsWith("/v1/ui/")
                || path.startsWith("/v1/screen/") || path.startsWith("/v1/global/")) {
            return ENDPOINT_AUTHENTICATED_CONTROL;
        }
        if (path.startsWith("/v1/")) return ENDPOINT_UNKNOWN;
        return ENDPOINT_LOCAL_LEGACY;
    }

    private static Response sourceDenied() {
        return json(403, "{\"ok\":false,\"error\":\"source_not_allowed\",\"code\":\"source_not_allowed\",\"auth\":{\"sourceAllowed\":false}}");
    }

    private Response authPolicy(String method, String target, int sourceClass, String authorization, InetAddress sourceAddress) {
        if (!BearerAuthPolicy.requiresRemoteBearer(method, target)
                && !BearerAuthPolicy.requiresControlScope(pathOnly(target))) return null;
        if (sourceClass != SourceAccessFilter.SOURCE_ALLOWED_REMOTE
                && (authorization == null || authorization.trim().isEmpty())) return null;
        BearerAuthPolicy.ParsedAuthorization parsed = BearerAuthPolicy.parse(authorization);
        if (parsed.status == BearerAuthPolicy.AUTH_MISSING) return authError("auth_required");
        if (parsed.status == BearerAuthPolicy.AUTH_MALFORMED) return authError("auth_malformed");
        BearerTokenManager.Verification verification = tokens().verify(parsed.token, sourceAddress.getHostAddress());
        if (verification.ok) {
            if (endpointClass(method, target) == ENDPOINT_TOKEN_MANAGEMENT
                    && !verification.record.hasScope(BearerTokenManager.SCOPE_TOKEN_MANAGEMENT)) {
                return json(403, "{\"ok\":false,\"error\":\"token_management_permission_required\",\"code\":\"token_management_permission_required\",\"outcome\":\"not_applied\"}");
            }
            return null;
        }
        return authError(verification.revoked ? "auth_revoked" : "auth_invalid");
    }

    private static Response authError(String code) {
        return json(401, "{\"ok\":false,\"error\":\"" + code + "\",\"code\":\"" + code +
                "\",\"auth\":{\"required\":true,\"scheme\":\"Bearer\",\"sourceAllowed\":true}}");
    }

    private static String bearerToken(String authorization) {
        BearerAuthPolicy.ParsedAuthorization parsed = BearerAuthPolicy.parse(authorization);
        return parsed.status == BearerAuthPolicy.AUTH_PRESENT ? parsed.token : "";
    }

    private String targetContextIdForToken(String token) {
        if (token == null || token.isEmpty()) return "local";
        BearerTokenManager.Verification verification = tokens().verify(token, "target-history");
        return verification.ok ? "token:" + verification.record.id : "local";
    }

    private String currentTargetContextId() {
        String contextId = requestTargetContextId.get();
        if (contextId == null || contextId.isEmpty()) contextId = lastTargetContextId;
        return contextId == null || contextId.isEmpty() ? "local" : contextId;
    }

    private Response health() {
        RemoteAccessConfig config = RemoteAccessConfig.load(this);
        String watchdog = tailscaleWatchdog == null
                ? TailscaleWatchdog.disabledStatusJson(this)
                : tailscaleWatchdog.statusJson();
        return json(200, "{\"ok\":true,\"service\":\"connected\",\"application\":" + applicationJson() +
                ",\"protocol\":{\"version\":" + PROTOCOL_VERSION +
                ",\"contractRevision\":\"" + CONTRACT_REVISION + "\"}" +
                ",\"capabilities\":" + capabilitiesJson() + ",\"lastEventTime\":" + lastEventTime +
                ",\"controlState\":\"" + controlOwnership.state() + "\"" +
                ",\"remoteAccess\":" + withTokenCount(config.summaryJson(activeBindHost, activeRemoteServing)) +
                ",\"webSocket\":{\"endpoint\":\"/v1/ws/control\",\"activeSessions\":" + activeWsSessions + "}" +
                ",\"tailscaleWatchdog\":" + watchdog + "}");
    }

    private Response adbWirelessEndpoint() {
        String token = requestBearerToken.get();
        requireScope(token, BearerTokenManager.SCOPE_ADB_WIRELESS_ENDPOINT, "adb_wireless_endpoint_permission_required");
        AdbWirelessDiscovery.Result result = adbWirelessDiscovery == null
                ? AdbWirelessDiscovery.Result.error("service_unavailable")
                : adbWirelessDiscovery.discover();
        StringBuilder body = new StringBuilder("{\"ok\":").append(result.ok)
                .append(",\"available\":").append(result.available)
                .append(",\"connectPort\":").append(result.connectPort)
                .append(",\"pairingPort\":").append(result.pairingPort)
                .append(",\"pairingMode\":").append(result.pairingMode);
        if (!result.reason.isEmpty()) body.append(",\"reason\":\"").append(escape(result.reason)).append("\"");
        return json(200, body.append("}").toString());
    }

    private String sessionReadyJson(boolean authenticated) {
        return "{\"type\":\"event\",\"event\":\"session.ready\",\"protocolVersion\":" + PROTOCOL_VERSION +
                ",\"requiresAuth\":" + !authenticated +
                ",\"serviceEpoch\":\"" + escape(serviceEpoch) + "\"" +
                ",\"application\":" + applicationJson() +
                ",\"contractRevision\":\"" + CONTRACT_REVISION + "\"" +
                ",\"platform\":{\"name\":\"android\",\"version\":\"" + escape(Build.VERSION.RELEASE) + "\"}" +
                ",\"capabilities\":" + capabilitiesJson() + "}";
    }

    private String applicationJson() {
        String versionName = "unknown";
        long versionCode = 0L;
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            versionName = info.versionName == null || info.versionName.isEmpty()
                    ? "unknown" : info.versionName;
            versionCode = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
        } catch (PackageManager.NameNotFoundException ignored) {
            // The running service package should always resolve; bounded empty metadata is safer.
        }
        return "{\"id\":\"" + escape(getPackageName()) + "\",\"versionName\":\"" +
                escape(versionName) + "\",\"versionCode\":" + Math.max(0L, versionCode) + "}";
    }

    private static String capabilitiesJson() {
        StringBuilder features = new StringBuilder("[\"windowTargeting\",\"explicitCaptureMode\",\"taskLifecycle\",\"conditionalWorkflows\",\"onDeviceAssistance\",\"textInputTargeting\"");
        if (Build.VERSION.SDK_INT >= 30) {
            features.append(",\"displayTargeting\",\"displayCapture\",\"screenshotCoordinates\"");
        }
        if (Build.VERSION.SDK_INT >= 34) features.append(",\"windowCapture\"");
        features.append("]");
        return "{\"profile\":\"" + CAPABILITY_PROFILE + "\",\"features\":" + features +
                ",\"assistance\":" + (instance == null ? "{\"enabled\":false,\"state\":\"disabled\"}" : D1Runtime.get(instance).statusJson()) +
                ",\"limits\":{},\"operations\":{\"workflow.run\":{\"mutates\":true,\"experimental\":true,\"semanticConditions\":true,\"maxSteps\":16,\"maxDepth\":2,\"maxBudgetMs\":5000}}}";
    }

    private Response remoteAccessStatus() {
        RemoteAccessConfig config = RemoteAccessConfig.load(this);
        return json(200, "{\"ok\":true,\"remoteAccess\":" + withTokenCount(config.statusJson(activeBindHost, activeRemoteServing)) +
                ",\"endpointClasses\":" + endpointClassesJson() + "}");
    }

    private Response remoteAccessUpdate(String body) {
        RemoteAccessConfig.Update update;
        try {
            update = parseRemoteAccessUpdate(body);
        } catch (IllegalArgumentException e) {
            return json(400, "{\"ok\":false,\"error\":\"invalid_remote_access_update\",\"message\":\"" + escape(e.getMessage()) + "\"}");
        }
        try {
            RemoteAccessConfig current = RemoteAccessConfig.load(this);
            RemoteAccessConfig config = current.with(update);
            restartHttpServer(config);
            RemoteAccessConfig.save(this, update);
            return json(200, "{\"ok\":true,\"remoteAccess\":" + withTokenCount(config.statusJson(activeBindHost, activeRemoteServing)) +
                    ",\"endpointClasses\":" + endpointClassesJson() + "}");
        } catch (RemoteAccessConfig.ValidationException e) {
            return json(400, "{\"ok\":false,\"error\":\"invalid_remote_access_config\",\"message\":\"" + escape(e.getMessage()) + "\"}");
        } catch (IOException e) {
            return json(400, "{\"ok\":false,\"error\":\"bind_failed\",\"message\":\"" + escape(e.getMessage()) + "\"}");
        }
    }

    private String withTokenCount(String json) {
        if (json.endsWith("}")) {
            return json.substring(0, json.length() - 1) + ",\"tokenCount\":" + tokens().count() + "}";
        }
        return json;
    }

    private Response localTokenCreate(String body) {
        Map<String, String> params = parseJsonObject(body);
        BearerTokenManager.CreatedToken created = tokens().create(params.getOrDefault("name", "local-management"), null);
        return json(200, "{\"ok\":true,\"token\":\"" + escape(created.token) + "\",\"tokenType\":\"Bearer\",\"tokenMetadata\":" +
                created.record.metadataJson() + "}");
    }

    private Response localTokenImport(String body) {
        Map<String, String> params = parseJsonObject(body);
        String rawToken = params.getOrDefault("token", "");
        if (rawToken.isEmpty()) {
            return json(400, "{\"ok\":false,\"error\":\"token_required\",\"code\":\"token_required\"}");
        }
        try {
            BearerTokenManager.TokenRecord record = tokens().importToken(
                    rawToken,
                    params.getOrDefault("name", "migrated-local-client"),
                    requestedScopes(params.get("requestedScopes"), true));
            clientRevoked(record.id);
            return json(200, "{\"ok\":true,\"tokenMetadata\":" + record.metadataJson() + "}");
        } catch (IllegalArgumentException e) {
            return json(400, "{\"ok\":false,\"error\":\"invalid_token\",\"code\":\"invalid_token\"}");
        }
    }

    private Response pairingStatus() {
        return json(200, pairingStatusJson(PairingSessionManager.get().status()));
    }

    private Response pairingStart(String body) {
        Map<String, String> params = parseJsonObject(body);
        Integer ttl = null;
        if (params.containsKey("ttlSeconds")) {
            try {
                ttl = Integer.parseInt(params.get("ttlSeconds"));
            } catch (NumberFormatException ignored) {
            }
        }
        PairingSessionManager.StartResult result = PairingSessionManager.get().start(ttl, params.get("clientHint"));
        if (!result.ok) return pairingError(409, result.error);
        return json(200, pairingStatusJson(result.status));
    }

    private Response pairingCancel() {
        return json(200, pairingStatusJson(PairingSessionManager.get().cancel()));
    }

    private Response pairingRegister(Map<String, String> params) {
        String pairingId = params.getOrDefault("pairingId", "");
        String pin = params.getOrDefault("pin", "");
        String clientName = params.getOrDefault("clientName", "").trim();
        if (pairingId.isEmpty() || pin.isEmpty() || clientName.isEmpty()) {
            return pairingError(400, "bad_request");
        }
        PairingSessionManager.RegisterResult result = PairingSessionManager.get().register(pairingId, pin);
        if (!result.ok) {
            int status = pairingErrorStatus(result.error);
            return pairingError(status, result.error);
        }
        BearerTokenManager.CreatedToken created = tokens().create(clientName, requestedScopes(params.get("requestedScopes"), false));
        return json(200, "{\"ok\":true,\"token\":\"" + escape(created.token) + "\",\"tokenType\":\"Bearer\",\"tokenMetadata\":" +
                created.record.metadataJson() + "}");
    }

    private static String pairingStatusJson(PairingSessionManager.Status status) {
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"active\":").append(status.active);
        if (!status.pairingId.isEmpty()) {
            sb.append(",\"pairingId\":\"").append(escape(status.pairingId)).append("\"");
            sb.append(",\"createdAt\":\"").append(escape(PairingSessionManager.instant(status.createdAt))).append("\"");
            sb.append(",\"expiresAt\":\"").append(escape(PairingSessionManager.instant(status.expiresAt))).append("\"");
            sb.append(",\"pinDigits\":").append(PairingSessionManager.PIN_DIGITS);
            sb.append(",\"attemptsRemaining\":").append(status.attemptsRemaining);
        }
        sb.append(",\"state\":\"").append(escape(status.state)).append("\"}");
        return sb.toString();
    }

    private static Response pairingError(int status, String code) {
        return json(status, "{\"ok\":false,\"error\":\"" + code + "\",\"code\":\"" + code +
                "\",\"auth\":{\"required\":true,\"scheme\":\"pairing-pin\",\"sourceAllowed\":true}}");
    }

    private static int pairingErrorStatus(String code) {
        if ("pairing_pin_invalid".equals(code)) return 400;
        if ("pairing_rate_limited".equals(code)) return 429;
        return 409;
    }

    private static List<String> requestedScopes(String rawScopes, boolean includeTokenManagementByDefault) {
        List<String> scopes = new ArrayList<>();
        String value = rawScopes == null ? "" : rawScopes;
        if (value.contains("control")) scopes.add("control");
        if (value.contains("token-management")) scopes.add("token-management");
        if (value.contains("termux-command")) scopes.add("termux-command");
        if (scopes.isEmpty()) {
            scopes.add("control");
            if (includeTokenManagementByDefault) scopes.add("token-management");
        }
        return scopes;
    }

    private Response tokenList() {
        List<BearerTokenManager.TokenRecord> records = tokens().list();
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"tokens\":[");
        for (int i = 0; i < records.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(records.get(i).metadataJson());
        }
        sb.append("]}");
        return json(200, sb.toString());
    }

    private Response tokenRevoke(String tokenId) {
        if (tokenId == null || tokenId.isEmpty()) return json(404, "{\"ok\":false,\"error\":\"not_found\",\"code\":\"not_found\"}");
        String decodedTokenId = decode(tokenId);
        if (!tokens().revoke(decodedTokenId)) return json(404, "{\"ok\":false,\"error\":\"not_found\",\"code\":\"not_found\"}");
        clientRevoked(decodedTokenId);
        targetHistoryStore.clear("token:" + decodedTokenId);
        return json(200, "{\"ok\":true}");
    }

    private BearerTokenManager tokens() {
        if (bearerTokens == null) {
            bearerTokens = new BearerTokenManager(this);
        }
        return bearerTokens;
    }

    private static String endpointClassesJson() {
        return "[" +
                endpointClassJson("local-only-management", "allowed", "denied", "denied") + "," +
                endpointClassJson("pairing-status", "allowed", "allowed without Bearer auth", "denied") + "," +
                endpointClassJson("remote-pairing", "denied", "allowed during active pairing with PIN", "denied") + "," +
                endpointClassJson("authenticated-control", "allowed for compatibility", "requires Bearer auth", "denied") + "," +
                endpointClassJson("limited-health", "allowed", "allowed without Bearer auth", "denied") + "," +
                endpointClassJson("token-management", "allowed", "requires Bearer auth", "denied") +
                "]";
    }

    private static String endpointClassJson(String className, String localhost, String allowedRemoteCidrs, String otherAddresses) {
        return "{" +
                "\"className\":\"" + escape(className) + "\"," +
                "\"localhost\":\"" + escape(localhost) + "\"," +
                "\"allowedRemoteCidrs\":\"" + escape(allowedRemoteCidrs) + "\"," +
                "\"otherAddresses\":\"" + escape(otherAddresses) + "\"" +
                "}";
    }

    private AccessibilityNodeInfo resolvedTargetRoot() {
        TargetSnapshot target = resolveTarget();
        return target == null ? null : target.root;
    }

    private TargetSnapshot resolveTarget() {
        return resolveTarget(OperationTargetConstraint.none(), true);
    }

    private TargetSnapshot resolveTarget(OperationTargetConstraint constraint, boolean remember) {
        constraint = workflowConstraint(constraint);
        long started = System.nanoTime();
        try { return resolveTargetMeasured(constraint, remember); }
        finally { performanceMetrics.phases.record(PhaseTimings.Phase.TARGET_RESOLUTION, System.nanoTime() - started); }
    }

    private TargetSnapshot resolveTargetMeasured(OperationTargetConstraint constraint, boolean remember) {
        List<AccessibilityWindowInfo> windows = allWindows();
        try {
            if (windows.isEmpty()) return null;
            long now = SystemClock.elapsedRealtime();
            List<TargetHistoryStore.WindowHint> history = targetHistoryStore.hints(currentTargetContextId(), now);
            List<Integer> ordered = WindowProbePlanner.order(windowProbeCandidates(windows), constraint, history,
                    preferredTargetWindowId, preferredTargetDisplayId);
            if (ordered.isEmpty()) {
                if (constraint == null || !constraint.specified()) clearTargetOverlay();
                return null;
            }
            Set<String> excludedPackages = ExcludedAppStore.load(this);
            long probeStarted = SystemClock.elapsedRealtime();
            for (int selected : ordered) {
                long timeoutMs = WindowRootProbeBudget.nextTimeoutMs(probeStarted, SystemClock.elapsedRealtime());
                if (timeoutMs <= 0L) break;
                AccessibilityNodeInfo root = windowRoot(windows.get(selected), timeoutMs);
                if (root == null) continue;
                boolean transferred = false;
                try {
                    String packageName = str(root.getPackageName());
                    if (root.getWindowId() != windows.get(selected).getId()) continue;
                    if (packageName.isEmpty() || excludedPackages.contains(packageName)
                            || (constraint != null && constraint.hasPackage()
                            && !constraint.packageName.equals(packageName))) continue;
                    TargetSnapshot target = targetSnapshot(windows, selected, root, packageName);
                    target.sensitivity = requireRootAccess(root);
                    if (remember) acceptResolvedTarget(target);
                    transferred = true;
                    return target;
                } finally { if (!transferred) root.recycle(); }
            }
            clearTargetOverlay();
            return null;
        } finally { recycleWindows(windows); }
    }

    private List<WindowTargetResolver.Candidate> windowProbeCandidates(
            List<AccessibilityWindowInfo> windows) {
        List<WindowTargetResolver.Candidate> candidates = new ArrayList<>();
        for (AccessibilityWindowInfo window : windows) {
            Rect bounds = new Rect();
            if (window != null) window.getBoundsInScreen(bounds);
            candidates.add(new WindowTargetResolver.Candidate(
                    window == null ? -1 : window.getId(),
                    window == null || Build.VERSION.SDK_INT < 30
                            ? Display.DEFAULT_DISPLAY : window.getDisplayId(),
                    window == null ? Integer.MIN_VALUE : window.getLayer(), "",
                    window != null && window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION,
                    false, window != null && window.isActive(),
                    window != null && window.isFocused(), bounds.left, bounds.top,
                    bounds.right, bounds.bottom));
        }
        return candidates;
    }

    private TargetSnapshot targetSnapshot(List<AccessibilityWindowInfo> windows,
                                          int selected, AccessibilityNodeInfo root,
                                          String packageName) {
        AccessibilityWindowInfo window = windows.get(selected);
        int windowId = window.getId();
        int displayId = Build.VERSION.SDK_INT >= 30 ? window.getDisplayId() : Display.DEFAULT_DISPLAY;
        Rect bounds = new Rect();
        window.getBoundsInScreen(bounds);
        Region actionableRegion = new Region(bounds);
        Region presentationRegion = new Region(bounds);
        int targetLayer = window.getLayer();
        for (int i = 0; i < windows.size(); i++) {
            AccessibilityWindowInfo blocker = windows.get(i);
            if (blocker == null || blocker.getId() == windowId || blocker.getLayer() <= targetLayer) continue;
            int blockerDisplay = Build.VERSION.SDK_INT >= 30
                    ? blocker.getDisplayId() : Display.DEFAULT_DISPLAY;
            if (blockerDisplay != displayId) continue;
            // Keep the target contour visually continuous across the system split divider.
            // Gesture hit testing still treats this window as blocked in isGesturePointBlocked().
            if (blocker.getType() == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER) continue;
            if (blocker.getType() == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
                    && getPackageName().equals(windowPackageName(blocker))) continue;
            Region blockerRegion = new Region();
            blocker.getRegionInScreen(blockerRegion);
            actionableRegion.op(blockerRegion, Region.Op.DIFFERENCE);
            Rect blockerBounds = blockerRegion.getBounds();
            boolean retainedChrome = TargetPresentationPolicy.retainsSystemChrome(
                    bounds.left, bounds.top, bounds.right, bounds.bottom,
                    blockerBounds.left, blockerBounds.top, blockerBounds.right, blockerBounds.bottom,
                    blocker.getType() == AccessibilityWindowInfo.TYPE_SYSTEM);
            if (!retainedChrome) presentationRegion.op(blockerRegion, Region.Op.DIFFERENCE);
        }
        return new TargetSnapshot(root, packageName, windowId, displayId,
                bounds, actionableRegion, presentationRegion);
    }

    private String windowPackageName(AccessibilityWindowInfo window) {
        AccessibilityNodeInfo root = windowRoot(window);
        if (root == null) return "";
        try {
            return str(root.getPackageName());
        } finally {
            root.recycle();
        }
    }

    private AccessibilityNodeInfo windowRoot(AccessibilityWindowInfo window) {
        return windowRoot(window, WindowRootProbeBudget.PER_WINDOW_TIMEOUT_MS);
    }

    private AccessibilityNodeInfo windowRoot(AccessibilityWindowInfo window, long timeoutMs) {
        if (window == null) return null;
        int displayId = Build.VERSION.SDK_INT >= 30
                ? window.getDisplayId() : Display.DEFAULT_DISPLAY;
        Rect bounds = new Rect();
        window.getBoundsInScreen(bounds);
        long now = SystemClock.elapsedRealtime();
        if (windowRootFailureCache.shouldSkip(window.getId(), displayId, window.getLayer(),
                bounds.left, bounds.top, bounds.right, bounds.bottom, now)) return null;

        AccessibilityWindowInfo ownedWindow = AccessibilityWindowInfo.obtain(window);
        PendingRootLookup pending = new PendingRootLookup();
        Future<?> future;
        try {
            future = windowRootExecutor.submit(() -> {
                AccessibilityNodeInfo root = null;
                try {
                    root = ownedWindow.getRoot();
                    pending.complete(root);
                    root = null;
                } finally {
                    if (root != null) root.recycle();
                    ownedWindow.recycle();
                }
            });
        } catch (RejectedExecutionException e) {
            ownedWindow.recycle();
            return null;
        }
        try {
            future.get(Math.max(1L, timeoutMs), TimeUnit.MILLISECONDS);
            AccessibilityNodeInfo root = pending.claim();
            if (root == null) {
                windowRootFailureCache.record(window.getId(), displayId, window.getLayer(),
                        bounds.left, bounds.top, bounds.right, bounds.bottom, now);
            } else {
                windowRootFailureCache.clear(window.getId(), displayId);
            }
            return root;
        } catch (TimeoutException | ExecutionException e) {
            pending.abandon();
            future.cancel(true);
            windowRootFailureCache.record(window.getId(), displayId, window.getLayer(),
                    bounds.left, bounds.top, bounds.right, bounds.bottom, now);
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pending.abandon();
            future.cancel(true);
            return null;
        }
    }

    private void acceptResolvedTarget(TargetSnapshot target) {
        if (target == null) return;
        preferredTargetWindowId = target.windowId;
        preferredTargetDisplayId = target.displayId;
        lastTargetContextId = currentTargetContextId();
        updateTargetOverlay(target);
        targetHistoryStore.record(lastTargetContextId, target.toHint(), SystemClock.elapsedRealtime());
    }

    private void recordTargetHint(String contextId, String packageName, int windowId, int displayId) {
        List<AccessibilityWindowInfo> windows = allWindows();
        for (AccessibilityWindowInfo window : windows) {
            if (window == null || window.getId() != windowId) continue;
            int currentDisplay = Build.VERSION.SDK_INT >= 30
                    ? window.getDisplayId() : Display.DEFAULT_DISPLAY;
            if (currentDisplay != displayId) continue;
            Rect bounds = new Rect();
            window.getBoundsInScreen(bounds);
            targetHistoryStore.record(contextId,
                    new TargetHistoryStore.WindowHint(packageName, windowId, displayId,
                            bounds.left, bounds.top, bounds.right, bounds.bottom),
                    SystemClock.elapsedRealtime());
            break;
        }
        recycleWindows(windows);
    }

    private void updateTargetOverlay(TargetSnapshot target) {
        ConnectionStatusOverlay overlay = connectionStatusOverlay;
        if (overlay == null) return;
        DisplayManager manager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        Display display = manager == null ? null : manager.getDisplay(target.displayId);
        DisplayMetrics metrics = new DisplayMetrics();
        if (display != null) display.getRealMetrics(metrics);
        if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) {
            metrics.setTo(getResources().getDisplayMetrics());
        }
        Rect focusedInput = new Rect();
        if (target.root != null && target.presentationRegion.getBounds().bottom < metrics.heightPixels - 120f * metrics.density) {
            AccessibilityNodeInfo focused = null;
            try {
                focused = target.root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                if (focused != null && focused.isEditable() && focused.getWindowId() == target.windowId) {
                    focused.getBoundsInScreen(focusedInput);
                    if (!focusedInput.intersect(target.presentationRegion.getBounds())) focusedInput.setEmpty();
                }
            } catch (RuntimeException ignored) {
                focusedInput.setEmpty();
            } finally {
                if (focused != null) focused.recycle();
            }
        }
        overlay.setTargetWindow(target.windowId, target.displayId, target.bounds, target.presentationRegion, focusedInput,
                metrics.widthPixels, metrics.heightPixels, metrics.density);
    }

    private void clearTargetOverlay() {
        ConnectionStatusOverlay overlay = connectionStatusOverlay;
        if (overlay != null) overlay.clearTargetWindow();
    }

    private List<AccessibilityWindowInfo> allWindows() {
        List<AccessibilityWindowInfo> out = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 30) {
            SparseArray<List<AccessibilityWindowInfo>> displays = getWindowsOnAllDisplays();
            if (displays != null) {
                for (int i = 0; i < displays.size(); i++) {
                    List<AccessibilityWindowInfo> displayWindows = displays.valueAt(i);
                    if (displayWindows != null) out.addAll(displayWindows);
                }
            }
        } else {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows != null) out.addAll(windows);
        }
        return out;
    }

    private static void recycleWindows(List<AccessibilityWindowInfo> windows) {
        for (AccessibilityWindowInfo window : windows) {
            if (window != null) window.recycle();
        }
    }

    private GestureDescription.Builder gestureBuilderForTarget(TargetRef target) {
        GestureDescription.Builder builder = new GestureDescription.Builder();
        if (Build.VERSION.SDK_INT >= 30 && target != null) builder.setDisplayId(target.displayId);
        return builder;
    }

    private Response uiTree(Map<String, String> params) { return readUiTree(params, false).tree; }

    private static final class UiTreeRead {
        final Response tree, current;
        final boolean sensitive;
        UiTreeRead(Response tree, Response current, boolean sensitive) {
            this.tree = tree; this.current = current; this.sensitive = sensitive;
        }
    }

    private UiTreeRead readUiTree(Map<String, String> params, boolean classifyForPush) {
        OperationTargetConstraint constraint = OperationTargetConstraint.from(params);
        if (!constraint.valid) return new UiTreeRead(targetConstraintError(constraint), null, true);
        TargetSnapshot target = resolveTarget(constraint, true);
        if (target == null) return new UiTreeRead(json(503, "{\"ok\":false,\"error\":\"no_root\"}"), null, true);
        AccessibilityNodeInfo root = target.root;
        long traversalStarted = System.nanoTime();
        try {
            if (classifyForPush && target.sensitivity == null) target.sensitivity = inspectSensitiveRoot(root);
            boolean sensitive = classifyForPush && target.sensitivity != SensitiveTreeInspector.Result.CLEAR;
            Response current = currentAppForTarget(target);
            boolean redact = boolParam(params, "redact", false);
            boolean onlyTextNodes = boolParam(params, "onlyTextNodes", false);
            int maxDepth = intParam(params, "maxDepth", 8);
            int maxNodes = intParam(params, "maxNodes", 500);
            Counter counter = new Counter(maxNodes);
            StringBuilder sb = new StringBuilder();
            if (onlyTextNodes) {
                sb.append("{\"ok\":true,\"target\":").append(target.ref().toJson()).append(",\"nodes\":[");
                appendFlatNodes(sb, root, 0, 0, maxDepth, redact, counter);
                sb.append("],\"truncated\":").append(counter.truncated).append("}");
            } else {
                sb.append("{\"ok\":true,\"target\":").append(target.ref().toJson()).append(",\"root\":");
                appendNode(sb, root, 0, 0, maxDepth, redact, counter);
                sb.append(",\"truncated\":").append(counter.truncated).append("}");
            }
            return new UiTreeRead(json(200, sb.toString()), current, sensitive);
        } finally {
            performanceMetrics.phases.record(PhaseTimings.Phase.UI_TRAVERSAL, System.nanoTime() - traversalStarted);
            root.recycle();
        }
    }

    private Response findTextResponse(Map<String, String> params) {
        OperationTargetConstraint constraint = OperationTargetConstraint.from(params);
        if (!constraint.valid) return targetConstraintError(constraint);
        SearchOptions options = SearchOptions.from(params);
        Match match = findMatch(options, constraint);
        if (match == null) return json(404, "{\"ok\":false,\"error\":\"not_found\"}");
        String body = "{\"ok\":true,\"node\":" + match.toJson(boolParam(params, "redact", false)) + "}";
        match.recycle();
        return json(200, body);
    }

    private Response clickText(Map<String, String> params) {
        OperationTargetConstraint constraint = OperationTargetConstraint.from(params);
        if (!constraint.valid) return targetConstraintError(constraint);
        SearchOptions options = SearchOptions.from(params);
        Match match = findMatch(options, constraint);
        if (match == null) return json(404, "{\"ok\":false,\"error\":\"not_found\"}");
        String targetJson = match.target == null ? "null" : match.target.toJson();
        ClickResult result;
        try {
            result = clickMatch(match);
        } finally {
            match.recycle();
        }
        return json(200, "{\"ok\":" + result.ok + ",\"strategy\":\"" + result.strategy +
                "\",\"target\":" + targetJson + "}");
    }

    private Response clickV1(Map<String, String> params) {
        Point point = pointParam(params);
        if (point != null) return tapResponse(params);
        return clickText(params);
    }

    private Response waitText(Map<String, String> params, boolean waitGone) {
        OperationTargetConstraint constraint = OperationTargetConstraint.from(params);
        if (!constraint.valid) return targetConstraintError(constraint);
        SearchOptions options = SearchOptions.from(params);
        int timeout = intParam(params, "timeout", 5000);
        int interval = Math.max(20, intParam(params, "interval", 100));
        long end = SystemClock.elapsedRealtime() + timeout;
        Match match = null;
        while (SystemClock.elapsedRealtime() < end) {
            checkDeadline();
            match = findMatch(options, constraint);
            if (waitGone) {
                if (match == null) return json(200, "{\"ok\":true,\"gone\":true}");
                match.recycle();
                match = null;
            } else if (match != null) {
                String body = "{\"ok\":true,\"node\":" + match.toJson(boolParam(params, "redact", false)) + "}";
                match.recycle();
                return json(200, body);
            }
            sleep(interval);
        }
        if (match != null) match.recycle();
        return json(404, "{\"ok\":false,\"error\":\"timeout\",\"texts\":" + visibleTextsJson(12, true) + "}");
    }

    private Response setText(Map<String, String> params) {
        String value = params.getOrDefault("value", "");
        boolean clear = boolParam(params, "clear", true);
        SearchOptions options = SearchOptions.from(params);
        if (options.needle.isEmpty()) {
            options = SearchOptions.from(aliasParam(params, "target", params.getOrDefault("target", "")));
        }
        OperationTargetConstraint constraint = OperationTargetConstraint.from(params);
        if (!constraint.valid) return targetConstraintError(constraint);
        String focusedParam = params.getOrDefault("focused", "false");
        if (!"true".equals(focusedParam) && !"false".equals(focusedParam))
            throw new OperationFailure("invalid_input_target", 400, "not_applied");
        if ("true".equals(focusedParam) && !options.needle.isEmpty())
            throw new OperationFailure("invalid_input_target", 400, "not_applied");
        boolean useFocus = options.needle.isEmpty();
        Match match = useFocus ? findFocusedEditable(constraint) : findEditableMatch(options, constraint);
        if (match == null) throw new OperationFailure(useFocus ? "no_focused_editable" : "not_found", 404, "not_applied");
        showPointGesture(match.centerX(), match.centerY());
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, clear ? value : match.text + value);
        String targetJson = match.target == null ? "null" : match.target.toJson();
        boolean ok;
        try {
            checkControl();
            ok = controlledNodeAction(match.node, AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        } finally {
            match.recycle();
        }
        if (!ok) throw new OperationFailure("set_text_rejected", 409, "not_applied");
        return json(200, "{\"ok\":true,\"target\":" + targetJson + "}");
    }

    private Response targetConstraintError(OperationTargetConstraint constraint) {
        return json(400, "{\"ok\":false,\"error\":\"" + escape(constraint.error) + "\"}");
    }

    private Response tapResponse(Map<String, String> params) {
        int x = intParam(params, "x", -1);
        int y = intParam(params, "y", -1);
        if (x < 0 || y < 0) return json(400, "{\"ok\":false,\"error\":\"missing_x_y\"}");
        CoordinateResolution point = resolveControlPoint(params, x, y);
        if (!point.ok) return coordinateError(point);
        String blocked = gestureBlockReason(point.target, point.x, point.y);
        if (!blocked.isEmpty()) return coordinateError(CoordinateResolution.error(blocked));
        boolean ok = tap(point.target, point.x, point.y);
        return json(200, "{\"ok\":" + ok + ",\"target\":" + point.target.toJson() +
                point.resultMetadata() + "}");
    }

    private Response swipeResponse(Map<String, String> params) {
        int x1 = intParam(params, "x1", -1);
        int y1 = intParam(params, "y1", -1);
        int x2 = intParam(params, "x2", -1);
        int y2 = intParam(params, "y2", -1);
        int duration = intParam(params, "duration", 300);
        if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) return json(400, "{\"ok\":false,\"error\":\"missing_coordinates\"}");
        CoordinateResolution start = resolveControlPoint(params, x1, y1);
        if (!start.ok) return coordinateError(start);
        CoordinateResolution end = resolveControlPoint(params, x2, y2);
        if (!end.ok) return coordinateError(end);
        if (!start.sameTarget(end)) return coordinateError(CoordinateResolution.error("stale_target"));
        int[] xs = new int[17], ys = new int[17];
        for (int step = 0; step <= 16; step++) {
            xs[step] = start.x + (end.x - start.x) * step / 16;
            ys[step] = start.y + (end.y - start.y) * step / 16;
        }
        String blocked = gestureBlockReason(start.target, xs, ys);
        if (!blocked.isEmpty()) return coordinateError(CoordinateResolution.error(blocked));
        boolean ok = swipe(start.target, start.x, start.y, end.x, end.y, duration);
        return json(200, "{\"ok\":" + ok + ",\"target\":" + start.target.toJson() +
                (start.transformed ? ",\"coordinateSpace\":\"screenshot\",\"screenX1\":" + start.x +
                        ",\"screenY1\":" + start.y + ",\"screenX2\":" + end.x + ",\"screenY2\":" + end.y : "") + "}");
    }

    private Response coordinateError(CoordinateResolution resolution) {
        int status = "capture_mapping_unavailable".equals(resolution.error)
                || "stale_target".equals(resolution.error)
                || "target_occluded".equals(resolution.error) ? 409 : 400;
        return json(status, "{\"ok\":false,\"error\":\"" + escape(resolution.error) + "\"}");
    }

    private CoordinateResolution resolveControlPoint(Map<String, String> params, int x, int y) {
        String coordinateSpace = params.getOrDefault("coordinateSpace", "screen");
        if ("screen".equals(coordinateSpace)) {
            OperationTargetConstraint constraint = OperationTargetConstraint.from(params);
            if (!constraint.valid) return CoordinateResolution.error(constraint.error);
            TargetSnapshot current = resolveTarget(constraint, true);
            if (current == null) return CoordinateResolution.error("target_not_found");
            TargetRef target = current.ref();
            current.root.recycle();
            return CoordinateResolution.screen(target, x, y);
        }
        if (!"screenshot".equals(coordinateSpace)) return CoordinateResolution.error("invalid_coordinate_space");
        String captureId = params.getOrDefault("captureId", "");
        if (captureId.isEmpty()) return CoordinateResolution.error("missing_capture_id");
        CaptureCoordinateMapping mapping = findCaptureMapping(captureId);
        if (mapping == null) return CoordinateResolution.error("capture_mapping_unavailable");
        if (!mapping.certain) return CoordinateResolution.error("capture_mapping_uncertain");
        TargetRef target = null;
        if (mapping.windowId >= 0) {
            TargetSnapshot current = resolveTarget(OperationTargetConstraint.exact(
                    mapping.packageName, mapping.windowId, mapping.displayId), false);
            if (current == null) return CoordinateResolution.error("stale_target");
            boolean unchanged = current.windowId == mapping.windowId
                    && current.displayId == mapping.displayId
                    && (mapping.packageName.isEmpty() || mapping.packageName.equals(current.packageName))
                    && current.bounds.equals(mapping.targetBounds);
            target = current.ref();
            current.root.recycle();
            if (!unchanged) return CoordinateResolution.error("stale_target");
        } else {
            OperationTargetConstraint constraint = OperationTargetConstraint.from(params);
            if (!constraint.valid) return CoordinateResolution.error(constraint.error);
            TargetSnapshot current = resolveTarget(constraint, false);
            if (current == null) return CoordinateResolution.error("target_not_found");
            target = current.ref();
            current.root.recycle();
        }
        ScreenshotCoordinateMapper.Result transformed = ScreenshotCoordinateMapper.map(
                x, y, mapping.imageWidth, mapping.imageHeight, mapping.bounds.left, mapping.bounds.top,
                mapping.bounds.right, mapping.bounds.bottom);
        if (!transformed.ok) return CoordinateResolution.error(transformed.error);
        return CoordinateResolution.transformed(target, transformed.x, transformed.y);
    }

    private Response scroll(Map<String, String> params) {
        OperationTargetConstraint constraint = OperationTargetConstraint.from(params);
        if (!constraint.valid) return targetConstraintError(constraint);
        TargetSnapshot snapshot = resolveTarget(constraint, true);
        if (snapshot == null) return json(404, "{\"ok\":false,\"error\":\"target_not_found\"}");
        TargetRef target = snapshot.ref();
        snapshot.root.recycle();
        String direction = params.getOrDefault("direction", "down");
        Rect screen = target.bounds;
        int x = screen.centerX();
        int top = Math.max(screen.top + 240, screen.height() / 4);
        int bottom = Math.max(top + 1, screen.bottom - 240);
        boolean ok = "up".equals(direction)
                ? swipe(target, x, top, x, bottom, intParam(params, "duration", 350))
                : swipe(target, x, bottom, x, top, intParam(params, "duration", 350));
        return json(200, "{\"ok\":" + ok + ",\"target\":" + target.toJson() + "}");
    }

    private Response scrollUntilText(Map<String, String> params) {
        OperationTargetConstraint constraint = OperationTargetConstraint.from(params);
        if (!constraint.valid) return targetConstraintError(constraint);
        SearchOptions options = SearchOptions.from(params);
        int attempts = intParam(params, "attempts", 8);
        int interval = Math.max(50, intParam(params, "interval", 250));
        int gestureDuration = Math.max(1, intParam(params, "duration", 350));
        String direction = params.getOrDefault("direction", "down");
        Map<String, String> scrollParams = new HashMap<>(params);
        scrollParams.put("direction", direction);
        for (int i = 0; i <= attempts; i++) {
            Match match = findMatch(options, constraint);
            if (match != null) {
                String body = "{\"ok\":true,\"attempts\":" + i + ",\"node\":" + match.toJson(boolParam(params, "redact", false)) + "}";
                match.recycle();
                return json(200, body);
            }
            if (i < attempts) {
                long iterationStarted = System.nanoTime();
                Response scrolled = scroll(scrollParams);
                if (!"true".equals(parseJsonObject(new String(scrolled.body, StandardCharsets.UTF_8)).get("ok")))
                    return scrolled;
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - iterationStarted);
                sleep(Math.max(0L, interval - elapsedMs));
            }
        }
        return json(404, "{\"ok\":false,\"error\":\"not_found\",\"texts\":" + visibleTextsJson(12, true) + "}");
    }

    private Response appLaunch(Map<String, String> params) {
        String pkg = params.getOrDefault("package", "");
        if (pkg.isEmpty()) return json(400, "{\"ok\":false,\"error\":\"missing_package\"}");
        PackageManager pm = getPackageManager();
        Intent intent = pm.getLaunchIntentForPackage(pkg);
        if (intent == null) return json(404, "{\"ok\":false,\"error\":\"no_launch_intent\"}");
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        performanceMetrics.beginLaunch(SystemClock.uptimeMillis());
        long dispatchStartedNanos = System.nanoTime();
        try {
            checkControl();
            controlledStartActivity(intent);
            performanceMetrics.recordLaunchDispatch(System.nanoTime() - dispatchStartedNanos, true);
            return json(200, "{\"ok\":true}");
        } catch (ControlOwnership.Unavailable | OperationFailure e) {
            throw e;
        } catch (Exception e) {
            performanceMetrics.recordLaunchDispatch(System.nanoTime() - dispatchStartedNanos, false);
            return json(500, "{\"ok\":false,\"error\":\"" + escape(e.getClass().getSimpleName()) + "\"}");
        }
    }

    private Response appStart(Map<String, String> params) {
        String component = params.getOrDefault("component", "");
        if (component.isEmpty()) return json(400, "{\"ok\":false,\"error\":\"missing_component\"}");
        ComponentName name = ComponentName.unflattenFromString(component);
        if (name == null && component.contains("/.")) {
            String[] parts = component.split("/", 2);
            name = new ComponentName(parts[0], parts[0] + parts[1]);
        }
        if (name == null) return json(400, "{\"ok\":false,\"error\":\"bad_component\"}");
        Intent intent = new Intent();
        intent.setComponent(name);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            checkControl();
            controlledStartActivity(intent);
            return json(200, "{\"ok\":true}");
        } catch (ControlOwnership.Unavailable | OperationFailure e) {
            throw e;
        } catch (Exception e) {
            return json(500, "{\"ok\":false,\"error\":\"" + escape(e.getClass().getSimpleName()) + "\"}");
        }
    }

    private WsCallResult executeWsOpenUri(String id, String paramsJson, long started) {
        OpenUriParams params;
        try {
            params = parseOpenUriParams(paramsJson);
        } catch (OpenUriParamException e) {
            return WsCallResult.error(id, e.code, e.code, elapsed(started));
        }

        String uriError = OpenUriContract.validateUri(params.uri);
        if (!uriError.isEmpty()) {
            return WsCallResult.error(id, uriError, uriError, elapsed(started));
        }
        String packageError = OpenUriContract.validatePackage(params.packageName, params.packagePresent);
        if (!packageError.isEmpty()) {
            return WsCallResult.error(id, packageError, packageError, elapsed(started));
        }

        final Uri data;
        try {
            data = Uri.parse(params.uri);
        } catch (RuntimeException e) {
            return WsCallResult.error(id, "invalid_uri", "invalid_uri", elapsed(started));
        }
        if (data == null || !data.isAbsolute() || data.getScheme() == null) {
            return WsCallResult.error(id, "invalid_uri", "invalid_uri", elapsed(started));
        }

        Intent intent = new Intent(Intent.ACTION_VIEW, data);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (params.packagePresent) intent.setPackage(params.packageName);

        final ComponentName resolved;
        try {
            resolved = intent.resolveActivity(getPackageManager());
        } catch (RuntimeException e) {
            return WsCallResult.error(id, "no_matching_activity", "no_matching_activity", elapsed(started));
        }
        if (resolved == null) {
            return WsCallResult.error(id, "no_matching_activity", "no_matching_activity", elapsed(started));
        }

        try {
            checkControl();
            controlledStartActivity(intent);
            return WsCallResult.ok(id,
                    "{\"ok\":true,\"resolved\":true,\"dispatched\":true}", elapsed(started));
        } catch (ControlOwnership.Unavailable | OperationFailure e) {
            throw e;
        } catch (RuntimeException e) {
            return WsCallResult.failure(id, "start_failed", failureOutcome("not_applied"), elapsed(started));
        }
    }

    private Response appCurrent(Map<String, String> params) {
        OperationTargetConstraint constraint = OperationTargetConstraint.from(params);
        if (!constraint.valid) return targetConstraintError(constraint);
        TargetSnapshot target = resolveTarget(constraint, true);
        if (target == null) return json(503, "{\"ok\":false,\"error\":\"no_root\"}");
        try { return currentAppForTarget(target); }
        finally { target.root.recycle(); }
    }

    private Response currentAppForTarget(TargetSnapshot target) {
        return json(200, "{\"ok\":true,\"package\":\"" + escape(target.packageName) +
                "\",\"className\":\"" + escape(str(target.root.getClassName())) +
                "\",\"target\":" + target.ref().toJson() + "}");
    }

    private String appList(Map<String, String> params) {
        boolean all = boolParam(params, "all", false);
        PackageManager pm = getPackageManager();
        List<AppEntry> entries = all ? installedAppEntries(pm) : launchableAppEntries(pm);
        sortAppEntries(entries);
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"all\":").append(all).append(",\"apps\":[");
        for (int i = 0; i < entries.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(entries.get(i).toJson());
        }
        sb.append("]}");
        return sb.toString();
    }

    private List<AppEntry> launchableAppEntries(PackageManager pm) {
        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> resolves = pm.queryIntentActivities(intent, 0);
        List<AppEntry> out = new ArrayList<>();
        for (ResolveInfo info : resolves) {
            if (info == null || info.activityInfo == null || info.activityInfo.packageName == null || info.activityInfo.name == null) {
                continue;
            }
            ApplicationInfo appInfo = info.activityInfo.applicationInfo;
            String packageName = info.activityInfo.packageName;
            String activityName = info.activityInfo.name;
            String label = str(info.loadLabel(pm));
            if (label.isEmpty() && appInfo != null) label = str(appInfo.loadLabel(pm));
            if (label.isEmpty()) label = packageName;
            boolean enabled = appInfo == null || (appInfo.enabled && info.activityInfo.enabled);
            out.add(new AppEntry(label, packageName, activityName, componentName(packageName, activityName), isSystemApp(appInfo), enabled, true));
        }
        return out;
    }

    private List<AppEntry> installedAppEntries(PackageManager pm) {
        List<ApplicationInfo> apps = pm.getInstalledApplications(0);
        List<AppEntry> out = new ArrayList<>();
        for (ApplicationInfo appInfo : apps) {
            if (appInfo == null || appInfo.packageName == null) continue;
            String packageName = appInfo.packageName;
            Intent launchIntent = pm.getLaunchIntentForPackage(packageName);
            String activityName = "";
            String component = "";
            boolean launchable = false;
            if (launchIntent != null) {
                ResolveInfo resolve = pm.resolveActivity(launchIntent, 0);
                if (resolve != null && resolve.activityInfo != null) {
                    activityName = str(resolve.activityInfo.name);
                    component = componentName(packageName, activityName);
                    launchable = !activityName.isEmpty();
                }
            }
            String label = str(appInfo.loadLabel(pm));
            if (label.isEmpty()) label = packageName;
            out.add(new AppEntry(label, packageName, activityName, component, isSystemApp(appInfo), appInfo.enabled, launchable));
        }
        return out;
    }

    private static boolean isSystemApp(ApplicationInfo appInfo) {
        return appInfo != null && (appInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
    }

    private static String componentName(String packageName, String activityName) {
        if (packageName == null || packageName.isEmpty() || activityName == null || activityName.isEmpty()) return "";
        if (activityName.startsWith(packageName + ".")) {
            return packageName + "/." + activityName.substring(packageName.length() + 1);
        }
        return packageName + "/" + activityName;
    }

    private static void sortAppEntries(List<AppEntry> entries) {
        for (int i = 1; i < entries.size(); i++) {
            AppEntry value = entries.get(i);
            int j = i - 1;
            while (j >= 0 && compareAppEntries(entries.get(j), value) > 0) {
                entries.set(j + 1, entries.get(j));
                j--;
            }
            entries.set(j + 1, value);
        }
    }

    private static int compareAppEntries(AppEntry left, AppEntry right) {
        int byLabel = left.label.toLowerCase(Locale.ROOT).compareTo(right.label.toLowerCase(Locale.ROOT));
        if (byLabel != 0) return byLabel;
        return left.packageName.compareTo(right.packageName);
    }

    private Response screenshot(Map<String, String> params) {
        ScreenshotCapture capture = captureScreenshot(params);
        if (capture.bytes == null) {
            int status = "unsupported_api_level".equals(capture.error)
                    || "unsupported_window_capture".equals(capture.error) ? 501
                    : "invalid_capture_mode".equals(capture.error) ? 400
                    : "target_not_found".equals(capture.error) ? 404
                    : "timeout".equals(capture.error) ? 504 : 500;
            return json(status, "{\"ok\":false,\"error\":\"" + escape(capture.error == null ? "capture_failed" : capture.error) + "\"}");
        }
        return bytes(200, "image/png", capture.bytes, capture.httpHeaders());
    }

    private ScreenshotCapture captureScreenshot(Map<String, String> params) {
        ScreenshotCapture capture = new ScreenshotCapture();
        capture.captureId = UUID.randomUUID().toString();
        capture.beginElapsedRealtimeMs = SystemClock.elapsedRealtime();
        if (Build.VERSION.SDK_INT < 30) {
            capture.error = "unsupported_api_level";
            capture.endElapsedRealtimeMs = SystemClock.elapsedRealtime();
            return capture;
        }
        OperationTargetConstraint constraint = OperationTargetConstraint.from(params);
        if (!constraint.valid) {
            capture.error = constraint.error;
            capture.endElapsedRealtimeMs = SystemClock.elapsedRealtime();
            return capture;
        }
        TargetSnapshot requestedTarget = resolveTarget(constraint, true);
        if (requestedTarget == null) {
            capture.error = "target_not_found";
            capture.endElapsedRealtimeMs = SystemClock.elapsedRealtime();
            return capture;
        }
        ConnectionStatusOverlay overlay = connectionStatusOverlay;
        boolean includeIndicator = boolParam(params, "includeIndicator", false);
        ScreenshotCaptureMode.Resolution captureMode = ScreenshotCaptureMode.resolve(
                params.get("captureMode"), Build.VERSION.SDK_INT, includeIndicator);
        if (!captureMode.ok) {
            requestedTarget.root.recycle();
            capture.error = captureMode.error;
            capture.endElapsedRealtimeMs = SystemClock.elapsedRealtime();
            return capture;
        }
        int screenshotWindowId = captureMode.windowScoped() ? requestedTarget.windowId : -1;
        int screenshotDisplayId = preferredTargetDisplayId;
        String screenshotPackageName = requestedTarget.packageName;
        Rect rootBounds = new Rect();
        requestedTarget.root.getBoundsInScreen(rootBounds);
        capture.targetBounds = new Rect(requestedTarget.bounds);
        capture.targetWindowId = requestedTarget.windowId;
        screenshotDisplayId = requestedTarget.displayId;
        requestedTarget.root.recycle();
        boolean windowScopedCapture = screenshotWindowId >= 0;
        capture.packageName = screenshotPackageName;
        prepareCaptureCoordinates(capture, windowScopedCapture, screenshotWindowId, screenshotDisplayId, rootBounds);
        capture.windowId = capture.targetWindowId;
        boolean suppressIndicator = overlay != null && !includeIndicator && !windowScopedCapture;
        if (suppressIndicator && !overlay.beginScreenshotSuppression(500L)) {
            capture.error = "indicator_suppression_timeout";
            capture.endElapsedRealtimeMs = SystemClock.elapsedRealtime();
            return capture;
        }
        AtomicBoolean indicatorRestored = new AtomicBoolean(false);
        Runnable restoreIndicator = () -> {
            if (suppressIndicator && indicatorRestored.compareAndSet(false, true)) {
                overlay.endScreenshotSuppression();
            }
        };
        CaptureCompletion<ScreenshotPixels> completion = new CaptureCompletion<>();
        Executor executor = command -> {
            try {
                screenshotExecutor.execute(command);
            } catch (RejectedExecutionException e) {
                // Never drop a platform callback that owns a hardware buffer.
                command.run();
            }
        };
        try {
            TargetSnapshot verified = resolveTarget(OperationTargetConstraint.exact("", capture.targetWindowId, screenshotDisplayId), false);
            if (verified == null) throw new OperationFailure("stale_target", 409, "not_applied");
            try {
                if (!verified.packageName.equals(screenshotPackageName) || !verified.bounds.equals(capture.targetBounds))
                    throw new OperationFailure("stale_target", 409, "not_applied");
            } finally { verified.root.recycle(); }
            if (!windowScopedCapture) requireDisplayCaptureAccess(screenshotDisplayId);
            checkDeadline();
            requireUsedSensitiveGrant();
            long acquisitionStarted = System.nanoTime();
            ScreenshotCallback callback = new ScreenshotCallback(completion, restoreIndicator,
                    now -> performanceMetrics.phases.record(PhaseTimings.Phase.CAPTURE_ACQUISITION, now - acquisitionStarted),
                    nanos -> performanceMetrics.phases.record(PhaseTimings.Phase.BITMAP_COPY, nanos),
                    nanos -> performanceMetrics.phases.record(PhaseTimings.Phase.PNG_ENCODING, nanos));
            if (windowScopedCapture) {
                takeScreenshotOfWindow(screenshotWindowId, executor, callback);
            } else {
                takeScreenshot(screenshotDisplayId, executor, callback);
            }
            if (completion.await(intParam(params, "timeout", 5000)) == null)
                completion.complete(ScreenshotPixels.failure("timeout"));
        } catch (OperationFailure e) {
            throw e;
        } catch (RuntimeException e) {
            completion.complete(ScreenshotPixels.failure(e.getClass().getSimpleName()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            completion.complete(ScreenshotPixels.failure("interrupted"));
        } finally {
            restoreIndicator.run();
        }
        ScreenshotPixels pixels = completion.value();
        capture.error = pixels.error;
        capture.bytes = pixels.bytes;
        capture.imageWidth = pixels.width;
        capture.imageHeight = pixels.height;
        capture.timestampElapsedRealtimeMs = pixels.timestamp;
        capture.endElapsedRealtimeMs = SystemClock.elapsedRealtime();
        if (capture.bytes != null) {
            finalizeCaptureCoordinates(capture);
            rememberCaptureMapping(capture.mapping);
        }
        return capture;
    }

    private void requireDisplayCaptureAccess(int displayId) {
        String token = requestBearerToken.get();
        if (token == null || token.isEmpty()) return;
        requireScope(token, BearerTokenManager.SCOPE_CONTROL, "control_permission_required");
        if (tokens().hasActiveScope(token, BearerTokenManager.SCOPE_SENSITIVE_UI_CONTROL)) {
            requestSensitiveGrant.set(true);
            return;
        }
        List<AccessibilityWindowInfo> windows = allWindows();
        boolean inspected = false;
        try {
            for (AccessibilityWindowInfo window : windows) {
                if (window == null || (Build.VERSION.SDK_INT >= 30 && window.getDisplayId() != displayId)) continue;
                Rect bounds = new Rect(); window.getBoundsInScreen(bounds);
                if (bounds.isEmpty()) continue;
                AccessibilityNodeInfo root = windowRoot(window);
                try {
                    if (root == null || root.getWindowId() != window.getId())
                        throw new OperationFailure("sensitive_ui_permission_required", 403, "not_applied");
                    requireRootAccess(root); inspected = true;
                }
                finally { if (root != null) root.recycle(); }
            }
            if (!inspected) throw new OperationFailure("sensitive_ui_permission_required", 403, "not_applied");
        } finally { recycleWindows(windows); }
    }

    private void prepareCaptureCoordinates(ScreenshotCapture capture, boolean windowScoped, int windowId,
                                           int displayId, Rect rootBounds) {
        capture.captureMode = windowScoped ? "window" : "display";
        capture.windowId = windowScoped ? windowId : -1;
        capture.displayId = displayId;
        Rect displayBounds = realDisplayBounds(capture.displayId);
        capture.displayMetricsCertain = displayBounds != null;
        if (displayBounds == null) displayBounds = screenBounds();
        capture.displayWidth = displayBounds.width();
        capture.displayHeight = displayBounds.height();
        if (!windowScoped) {
            capture.captureBounds = displayBounds;
            capture.boundsSource = "display";
            return;
        }
        List<AccessibilityWindowInfo> windows = allWindows();
        if (windows != null) {
            for (AccessibilityWindowInfo window : windows) {
                if (window == null || window.getId() != windowId) continue;
                Rect bounds = new Rect();
                window.getBoundsInScreen(bounds);
                if (!bounds.isEmpty()) {
                    capture.captureBounds = bounds;
                    capture.boundsSource = "accessibility_window";
                    if (Build.VERSION.SDK_INT >= 30) capture.displayId = window.getDisplayId();
                    Rect selectedDisplay = realDisplayBounds(capture.displayId);
                    capture.displayMetricsCertain = selectedDisplay != null;
                    if (selectedDisplay != null) {
                        capture.displayWidth = selectedDisplay.width();
                        capture.displayHeight = selectedDisplay.height();
                    }
                }
                break;
            }
            recycleWindows(windows);
        }
        if (capture.captureBounds == null && rootBounds != null && !rootBounds.isEmpty()) {
            capture.captureBounds = new Rect(rootBounds);
            capture.boundsSource = "active_root_fallback";
        }
    }

    private Rect realDisplayBounds(int displayId) {
        DisplayManager manager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        Display display = manager == null ? null : manager.getDisplay(displayId);
        if (display == null && manager != null) display = manager.getDisplay(Display.DEFAULT_DISPLAY);
        if (display != null) {
            DisplayMetrics metrics = new DisplayMetrics();
            display.getRealMetrics(metrics);
            if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                return new Rect(0, 0, metrics.widthPixels, metrics.heightPixels);
            }
        }
        return null;
    }

    private void finalizeCaptureCoordinates(ScreenshotCapture capture) {
        Rect bounds = capture.captureBounds;
        if ("display".equals(capture.captureMode) && !capture.displayMetricsCertain) {
            capture.displayWidth = capture.imageWidth;
            capture.displayHeight = capture.imageHeight;
            bounds = new Rect(0, 0, capture.imageWidth, capture.imageHeight);
            capture.boundsSource = "display_bitmap";
        }
        boolean exactDisplay = capture.displayMetricsCertain && capture.imageWidth == capture.displayWidth
                && capture.imageHeight == capture.displayHeight
                && capture.displayWidth > 0 && capture.displayHeight > 0;
        if (exactDisplay) {
            bounds = new Rect(0, 0, capture.displayWidth, capture.displayHeight);
            capture.boundsSource = "bitmap_matches_display";
        }
        boolean valid = bounds != null && !bounds.isEmpty() && capture.imageWidth > 0 && capture.imageHeight > 0;
        boolean withinDisplay = valid && bounds.left >= 0 && bounds.top >= 0
                && bounds.right <= capture.displayWidth && bounds.bottom <= capture.displayHeight;
        boolean boundsVerifiable = capture.displayMetricsCertain || "display_bitmap".equals(capture.boundsSource);
        boolean certain = withinDisplay && boundsVerifiable
                && (exactDisplay || "display".equals(capture.boundsSource)
                || "display_bitmap".equals(capture.boundsSource)
                || "accessibility_window".equals(capture.boundsSource));
        if (!valid) bounds = new Rect();
        double scaleX = valid ? ((double) bounds.width()) / capture.imageWidth : 0.0;
        double scaleY = valid ? ((double) bounds.height()) / capture.imageHeight : 0.0;
        capture.mapping = new CaptureCoordinateMapping(capture.captureId, capture.captureMode,
                capture.packageName, capture.displayId, capture.windowId, capture.imageWidth, capture.imageHeight,
                capture.displayWidth, capture.displayHeight, bounds, scaleX, scaleY, certain,
                capture.boundsSource, capture.targetBounds, SystemClock.elapsedRealtime());
    }

    private void rememberCaptureMapping(CaptureCoordinateMapping mapping) {
        if (mapping == null) return;
        synchronized (captureMappingsLock) {
            pruneCaptureMappingsLocked(SystemClock.elapsedRealtime());
            captureMappings.put(mapping.captureId, mapping);
            while (captureMappings.size() > CAPTURE_MAPPING_LIMIT) {
                Iterator<String> iterator = captureMappings.keySet().iterator();
                if (!iterator.hasNext()) break;
                iterator.next();
                iterator.remove();
            }
        }
    }

    private CaptureCoordinateMapping findCaptureMapping(String captureId) {
        synchronized (captureMappingsLock) {
            pruneCaptureMappingsLocked(SystemClock.elapsedRealtime());
            return captureMappings.get(captureId);
        }
    }

    private void pruneCaptureMappingsLocked(long now) {
        Iterator<Map.Entry<String, CaptureCoordinateMapping>> iterator = captureMappings.entrySet().iterator();
        while (iterator.hasNext()) {
            CaptureCoordinateMapping mapping = iterator.next().getValue();
            if (now - mapping.createdElapsedRealtimeMs > CAPTURE_MAPPING_TTL_MS) iterator.remove();
        }
    }

    private ClickResult clickMatch(Match match) {
        showPointGesture(match.centerX(), match.centerY());
        checkControl();
        if (controlledNodeAction(match.node, AccessibilityNodeInfo.ACTION_CLICK, null)) {
            return new ClickResult(true, "node");
        }
        AccessibilityNodeInfo parent = match.node.getParent();
        while (parent != null) {
            AccessibilityNodeInfo next;
            try {
                if (parent.isClickable()
                        && controlledNodeAction(parent, AccessibilityNodeInfo.ACTION_CLICK, null)) {
                    return new ClickResult(true, "clickable_parent");
                }
                next = parent.getParent();
            } finally {
                parent.recycle();
            }
            parent = next;
        }
        return new ClickResult(dispatchTap(match.target, match.centerX(), match.centerY()), "tap");
    }

    private boolean tap(TargetRef target, int x, int y) {
        if (Build.VERSION.SDK_INT < 24) return false;
        showPointGesture(x, y);
        return dispatchTap(target, x, y);
    }

    private boolean dispatchTap(TargetRef target, int x, int y) {
        if (Build.VERSION.SDK_INT < 24) return false;
        if (target == null || isGesturePointBlocked(target, x, y)) return false;
        Path path = new Path();
        path.moveTo(x, y);
        checkControl();
        return dispatchAndAwaitGesture(gestureBuilderForTarget(target)
                .addStroke(new GestureDescription.StrokeDescription(path, 0, 50)).build(), 50);
    }

    private boolean swipe(TargetRef target, int x1, int y1, int x2, int y2, int duration) {
        if (Build.VERSION.SDK_INT < 24) return false;
        int[] xs = new int[17], ys = new int[17];
        for (int step = 0; step <= 16; step++) {
            xs[step] = x1 + (x2 - x1) * step / 16;
            ys[step] = y1 + (y2 - y1) * step / 16;
        }
        if (!gestureBlockReason(target, xs, ys).isEmpty()) return false;
        showSwipeGesture(x1, y1, x2, y2, duration);
        Path path = new Path();
        path.moveTo(x1, y1);
        path.lineTo(x2, y2);
        checkControl();
        return dispatchAndAwaitGesture(gestureBuilderForTarget(target)
                .addStroke(new GestureDescription.StrokeDescription(path, 0, Math.max(1, duration))).build(),
                Math.max(1, duration));
    }

    private boolean dispatchAndAwaitGesture(GestureDescription gesture, int durationMs) {
        CaptureCompletion<Boolean> completion = new CaptureCompletion<>();
        long started = System.nanoTime();
        boolean accepted;
        try {
            accepted = controlledDispatch(() -> dispatchGesture(gesture, new GestureResultCallback() {
                @Override public void onCompleted(GestureDescription ignored) { completion.complete(true); }
                @Override public void onCancelled(GestureDescription ignored) { completion.complete(false); }
            }, null));
        } finally { performanceMetrics.phases.record(PhaseTimings.Phase.GESTURE_DISPATCH, System.nanoTime() - started); }
        if (!accepted) return false;
        long waiting = System.nanoTime();
        try {
            GestureWait.await(completion, durationMs, this::checkControl);
            return true;
        } finally { performanceMetrics.phases.record(PhaseTimings.Phase.GESTURE_COMPLETION, System.nanoTime() - waiting); }
    }

    private boolean isGesturePointBlocked(TargetRef target, int x, int y) {
        return !gestureBlockReason(target, x, y).isEmpty();
    }

    private String gestureBlockReason(TargetRef target, int x, int y) {
        return gestureBlockReason(target, new int[]{x}, new int[]{y});
    }

    private String gestureBlockReason(TargetRef target, int[] xs, int[] ys) {
        if (target == null) return "stale_target";
        for (int i = 0; i < xs.length; i++) {
            if (!target.bounds.contains(xs[i], ys[i])) return "target_outside";
            if (!target.actionableRegion.contains(xs[i], ys[i])) return "target_occluded";
        }
        List<AccessibilityWindowInfo> windows = allWindows();
        try {
            int targetLayer = Integer.MIN_VALUE;
            for (AccessibilityWindowInfo window : windows) {
                if (window != null && window.getId() == target.windowId
                        && (Build.VERSION.SDK_INT < 30 || window.getDisplayId() == target.displayId)) {
                    Rect currentBounds = new Rect(); window.getBoundsInScreen(currentBounds);
                    if (!currentBounds.equals(target.bounds)) { return "stale_target"; }
                    AccessibilityNodeInfo root = windowRoot(window);
                    String packageName;
                    try {
                        if (root == null || root.getWindowId() != target.windowId) return "stale_target";
                        packageName = str(root.getPackageName());
                        requireRootAccess(root);
                    } finally { if (root != null) root.recycle(); }
                    if (!target.packageName.equals(packageName)) {
                        return "stale_target";
                    }
                    targetLayer = window.getLayer();
                    break;
                }
            }
            if (targetLayer == Integer.MIN_VALUE) {
                return "stale_target";
            }
            for (AccessibilityWindowInfo window : windows) {
                if (window == null || window.getId() == target.windowId || window.getLayer() <= targetLayer) continue;
                int displayId = Build.VERSION.SDK_INT >= 30 ? window.getDisplayId() : Display.DEFAULT_DISPLAY;
                if (displayId != target.displayId) continue;
                Region touchable = new Region();
                window.getRegionInScreen(touchable);
                for (int i = 0; i < xs.length; i++) {
                    if (touchable.contains(xs[i], ys[i])) {
                        return "target_occluded";
                    }
                }
            }
            return "";
        } finally { recycleWindows(windows); }
    }

    private Match findMatch(SearchOptions options) {
        return findMatch(options, OperationTargetConstraint.none());
    }

    private Match findMatch(SearchOptions options, OperationTargetConstraint constraint) {
        if (options.needle.isEmpty()) throw new OperationFailure("invalid_selector", 400, "not_applied");
        return findAcrossWindows(options, constraint, MATCH_ANY);
    }

    private Match findEditableMatch(SearchOptions options, OperationTargetConstraint constraint) {
        return findAcrossWindows(options, constraint, MATCH_EDITABLE);
    }

    private Match findEditableMatch(AccessibilityNodeInfo root, SearchOptions options, TargetRef target,
            SearchCoverage coverage) {
        TextInputTargetResolver resolver = new TextInputTargetResolver(
                node -> nodeMatches(node, options), this::checkDeadline, root.getWindowId(), coverage);
        AccessibilityNodeInfo editable = resolver.resolve(root);
        if (editable == null) return null;
        try { return Match.from(editable, target); }
        finally { editable.recycle(); }
    }

    private Match findFocusedEditable(OperationTargetConstraint constraint) {
        TargetSnapshot target = resolveTarget(constraint, true);
        if (target == null) throw new OperationFailure("tree_unavailable", 503, "not_applied");
        try {
            AccessibilityNodeInfo focused = target.root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (focused != null) {
                try {
                    if (focused.getWindowId() != target.windowId)
                        throw new OperationFailure("stale_target", 409, "not_applied");
                    if (focused.isEditable()) return Match.from(focused, target.ref());
                } finally {
                    focused.recycle();
                }
            }
            SearchCoverage coverage = new SearchCoverage();
            Match match = findFocusedEditable(target.root, target.ref(), coverage, 0);
            if (match == null && !coverage.provesAbsence())
                throw new OperationFailure("tree_unavailable", 503, "not_applied");
            return match;
        } finally {
            target.root.recycle();
        }
    }

    private Match findFocusedEditable(AccessibilityNodeInfo node, TargetRef target,
            SearchCoverage coverage, int depth) {
        if (!coverage.visit(depth)) return null;
        if (node.isEditable() && node.isFocused()) return Match.from(node, target);
        for (int i = 0; i < node.getChildCount() && coverage.hasBudget(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) { coverage.unavailable(); continue; }
            Match match;
            try { match = findFocusedEditable(child, target, coverage, depth + 1); }
            finally { child.recycle(); }
            if (match != null) return match;
        }
        return null;
    }

    private Match findMatch(AccessibilityNodeInfo node, SearchOptions options, TargetRef target,
            SearchCoverage coverage, int depth) {
        if (!coverage.visit(depth)) return null;
        if (nodeMatches(node, options)) return Match.from(node, target);
        for (int i = 0; i < node.getChildCount() && coverage.hasBudget(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) { coverage.unavailable(); continue; }
            Match match;
            try { match = findMatch(child, options, target, coverage, depth + 1); }
            finally { child.recycle(); }
            if (match != null) return match;
        }
        return null;
    }

    private static final int MATCH_ANY = 0;
    private static final int MATCH_EDITABLE = 1;

    private Match findAcrossWindows(SearchOptions options, OperationTargetConstraint constraint, int mode) {
        constraint = workflowConstraint(constraint);
        List<AccessibilityWindowInfo> windows = allWindows();
        if (windows.isEmpty()) throw new OperationFailure("tree_unavailable", 503, "not_applied");
        SearchCoverage coverage = new SearchCoverage();
        Match result = null;
        try {
            long now = SystemClock.elapsedRealtime();
            List<TargetHistoryStore.WindowHint> history = targetHistoryStore.hints(currentTargetContextId(), now);
            List<WindowTargetResolver.Candidate> candidates = windowProbeCandidates(windows);
            List<Integer> ordered = WindowProbePlanner.order(candidates, constraint, history,
                    preferredTargetWindowId, preferredTargetDisplayId);
            Set<String> excludedPackages = ExcludedAppStore.load(this);
            long probeStarted = SystemClock.elapsedRealtime();
            for (int selected : ordered) {
                checkDeadline();
                if (!coverage.hasBudget()) break;
                long timeoutMs = WindowRootProbeBudget.nextTimeoutMs(probeStarted, SystemClock.elapsedRealtime());
                if (timeoutMs <= 0L) { coverage.unavailable(); break; }
                AccessibilityNodeInfo root = windowRoot(windows.get(selected), timeoutMs);
                if (root == null) { coverage.unavailable(); continue; }
                try {
                    if (root.getWindowId() != windows.get(selected).getId()) { coverage.unavailable(); continue; }
                    String packageName = str(root.getPackageName());
                    if (packageName.isEmpty()) { coverage.unavailable(); continue; }
                    if (excludedPackages.contains(packageName)
                            || (constraint != null && constraint.hasPackage()
                            && !constraint.packageName.equals(packageName))) continue;
                    requireRootAccess(root);
                    TargetSnapshot snapshot = targetSnapshot(windows, selected, root, packageName);
                    TargetRef target = snapshot.ref();
                    if (mode == MATCH_EDITABLE) result = findEditableMatch(root, options, target, coverage);
                    else result = findMatch(root, options, target, coverage, 0);
                    if (result != null) {
                        acceptResolvedTarget(snapshot);
                        break;
                    }
                } catch (OperationFailure e) {
                    throw e;
                } catch (RuntimeException e) {
                    if (result != null) { result.recycle(); result = null; }
                    coverage.unavailable();
                } finally {
                    root.recycle();
                }
            }
        } finally {
            recycleWindows(windows);
        }
        if (result == null && !coverage.provesAbsence())
            throw new OperationFailure("tree_unavailable", 503, "not_applied");
        return result;
    }

    private boolean nodeMatches(AccessibilityNodeInfo node, SearchOptions options) {
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        if (options.visibleOnly && !isVisible(bounds)) return false;
        if (options.clickableOnly && !node.isClickable() && !hasClickableParent(node)) return false;
        if ("text".equals(options.field)) return valueMatches(str(node.getText()), options);
        if ("desc".equals(options.field)) return valueMatches(str(node.getContentDescription()), options);
        if ("viewId".equals(options.field)) return valueMatches(str(node.getViewIdResourceName()), options);
        return valueMatches(str(node.getText()), options)
                || valueMatches(str(node.getContentDescription()), options)
                || valueMatches(str(node.getViewIdResourceName()), options);
    }

    private boolean hasClickableParent(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo parent = node.getParent();
        while (parent != null) {
            if (parent.isClickable()) {
                parent.recycle();
                return true;
            }
            AccessibilityNodeInfo next = parent.getParent();
            parent.recycle();
            parent = next;
        }
        return false;
    }

    private boolean valueMatches(String value, SearchOptions options) {
        if (value.isEmpty()) return false;
        String lower = value.toLowerCase(Locale.ROOT);
        return options.exact ? lower.equals(options.needle) : lower.contains(options.needle);
    }

    private Rect screenBounds() {
        AccessibilityNodeInfo root = resolvedTargetRoot();
        Rect rect = new Rect(0, 0, 1080, 2400);
        if (root != null) {
            root.getBoundsInScreen(rect);
            root.recycle();
        }
        return rect;
    }

    private boolean isVisible(Rect bounds) {
        return bounds.width() > 0 && bounds.height() > 0 && bounds.right > 0 && bounds.bottom > 0;
    }

    private void appendNode(StringBuilder sb, AccessibilityNodeInfo node, int depth, int index, int maxDepth, boolean redact, Counter counter) {
        counter.count++;
        if (counter.count > counter.max) {
            counter.truncated = true;
            sb.append("{}");
            return;
        }
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        sb.append("{");
        field(sb, "text", filter(str(node.getText()), redact));
        comma(sb); field(sb, "desc", filter(str(node.getContentDescription()), redact));
        comma(sb); field(sb, "viewId", str(node.getViewIdResourceName()));
        comma(sb); field(sb, "className", str(node.getClassName()));
        comma(sb); sb.append("\"clickable\":").append(node.isClickable());
        comma(sb); sb.append("\"editable\":").append(node.isEditable());
        comma(sb); sb.append("\"focused\":").append(node.isFocused());
        comma(sb); sb.append("\"enabled\":").append(node.isEnabled());
        comma(sb); sb.append("\"depth\":").append(depth);
        comma(sb); sb.append("\"index\":").append(index);
        comma(sb); field(sb, "bounds", boundsString(bounds));
        comma(sb); sb.append("\"children\":[");
        if (depth < maxDepth) {
            boolean first = true;
            for (int i = 0; i < node.getChildCount() && !counter.truncated; i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child == null) continue;
                if (!first) sb.append(",");
                appendNode(sb, child, depth + 1, i, maxDepth, redact, counter);
                child.recycle();
                first = false;
            }
        }
        sb.append("]}");
    }

    private void appendFlatNodes(StringBuilder sb, AccessibilityNodeInfo node, int depth, int index, int maxDepth, boolean redact, Counter counter) {
        if (counter.truncated || depth > maxDepth) return;
        boolean hasText = !str(node.getText()).isEmpty() || !str(node.getContentDescription()).isEmpty();
        if (hasText) {
            if (counter.count >= counter.max) {
                counter.truncated = true;
                return;
            }
            if (counter.count > 0) sb.append(",");
            counter.count++;
            Match match = Match.from(node);
            sb.append(match.toJson(redact));
            match.recycle();
        }
        for (int i = 0; i < node.getChildCount() && !counter.truncated; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            appendFlatNodes(sb, child, depth + 1, i, maxDepth, redact, counter);
            child.recycle();
        }
    }

    private String visibleTextsJson(int limit, boolean redact) {
        AccessibilityNodeInfo root = resolvedTargetRoot();
        if (root == null) return "[]";
        try {
            List<String> texts = new ArrayList<>();
            collectVisibleTexts(root, texts, limit, redact);
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < texts.size(); i++) {
                if (i > 0) sb.append(",");
                sb.append("\"").append(escape(texts.get(i))).append("\"");
            }
            sb.append("]");
            return sb.toString();
        } finally {
            root.recycle();
        }
    }

    private void collectVisibleTexts(AccessibilityNodeInfo node, List<String> out, int limit, boolean redact) {
        if (out.size() >= limit) return;
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        String text = str(node.getText());
        if (!text.isEmpty() && isVisible(bounds)) out.add(filter(text, redact));
        String desc = str(node.getContentDescription());
        if (out.size() < limit && !desc.isEmpty() && !desc.equals(text) && isVisible(bounds)) out.add(filter(desc, redact));
        for (int i = 0; i < node.getChildCount() && out.size() < limit; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            collectVisibleTexts(child, out, limit, redact);
            child.recycle();
        }
    }

    private static Map<String, String> aliasParam(Map<String, String> params, String key, String value) {
        Map<String, String> copy = new HashMap<>(params);
        copy.put("text", value);
        copy.remove(key);
        return copy;
    }

    private static final class PendingRootLookup {
        private AccessibilityNodeInfo root;
        private boolean abandoned;

        synchronized void complete(AccessibilityNodeInfo value) {
            if (abandoned) {
                if (value != null) value.recycle();
                return;
            }
            root = value;
        }

        synchronized AccessibilityNodeInfo claim() {
            AccessibilityNodeInfo value = root;
            root = null;
            return value;
        }

        synchronized void abandon() {
            abandoned = true;
            if (root != null) {
                root.recycle();
                root = null;
            }
        }
    }

    private static final class TargetSnapshot {
        SensitiveTreeInspector.Result sensitivity;
        final AccessibilityNodeInfo root;
        final String packageName;
        final int windowId;
        final int displayId;
        final Rect bounds;
        final Region actionableRegion;
        final Region presentationRegion;

        TargetSnapshot(AccessibilityNodeInfo root, String packageName, int windowId, int displayId,
                       Rect bounds, Region actionableRegion, Region presentationRegion) {
            this.root = root;
            this.packageName = packageName == null ? "" : packageName;
            this.windowId = windowId;
            this.displayId = displayId;
            this.bounds = new Rect(bounds);
            this.actionableRegion = new Region(actionableRegion);
            this.presentationRegion = new Region(presentationRegion);
        }

        TargetRef ref() {
            return new TargetRef(packageName, windowId, displayId, bounds, actionableRegion);
        }

        TargetHistoryStore.WindowHint toHint() {
            return new TargetHistoryStore.WindowHint(packageName, windowId, displayId,
                    bounds.left, bounds.top, bounds.right, bounds.bottom);
        }
    }

    private static final class TargetRef {
        final String packageName;
        final int windowId;
        final int displayId;
        final Rect bounds;
        final Region actionableRegion;

        TargetRef(String packageName, int windowId, int displayId, Rect bounds, Region actionableRegion) {
            this.packageName = packageName == null ? "" : packageName;
            this.windowId = windowId;
            this.displayId = displayId;
            this.bounds = new Rect(bounds);
            this.actionableRegion = new Region(actionableRegion);
        }

        String toJson() {
            return "{\"package\":\"" + escape(packageName) + "\",\"windowId\":" + windowId
                    + ",\"displayId\":" + displayId + ",\"bounds\":\"" + boundsString(bounds) + "\"}";
        }
    }

    private static String filter(String value, boolean redact) {
        if (!redact || value.isEmpty()) return value;
        String out = EMAIL.matcher(value).replaceAll("[email]");
        out = PHONE.matcher(out).replaceAll("[number]");
        return out;
    }

    private static void field(StringBuilder sb, String name, String value) {
        sb.append("\"").append(name).append("\":\"").append(escape(value)).append("\"");
    }

    private static void comma(StringBuilder sb) {
        sb.append(",");
    }

    private static String boundsString(Rect bounds) {
        return bounds.left + "," + bounds.top + "," + bounds.right + "," + bounds.bottom;
    }

    private static String str(CharSequence value) {
        return value == null ? "" : value.toString();
    }

    private static String escape(String value) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\': out.append("\\\\"); break;
                case '"': out.append("\\\""); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
            }
        }
        return out.toString();
    }

    private static Map<String, String> parseQuery(String query) {
        Map<String, String> out = new HashMap<>();
        if (query.isEmpty()) return out;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            String value = eq >= 0 ? pair.substring(eq + 1) : "";
            out.put(decode(key), decode(value));
        }
        return out;
    }

    private static String decode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private static Map<String, String> parseJsonObject(String json) {
        JsonCursor cursor = new JsonCursor(json == null ? "" : json);
        Map<String, String> out = new HashMap<>();
        cursor.skipWhitespace();
        if (!cursor.consume('{')) return out;
        parseJsonMembers(cursor, out);
        return out;
    }

    private static String extractJsonMemberObject(String json, String memberName) {
        JsonCursor cursor = new JsonCursor(json == null ? "" : json);
        cursor.skipWhitespace();
        if (!cursor.consume('{')) return "{}";
        while (true) {
            cursor.skipWhitespace();
            if (cursor.consume('}')) return "{}";
            String key = cursor.readString();
            if (key == null) return "{}";
            cursor.skipWhitespace();
            if (!cursor.consume(':')) return "{}";
            cursor.skipWhitespace();
            if (memberName.equals(key) && cursor.peek() == '{') {
                int start = cursor.pos;
                cursor.skipValue();
                return json.substring(start, cursor.pos);
            }
            cursor.skipValue();
            cursor.skipWhitespace();
            if (cursor.consume(',')) continue;
            cursor.consume('}');
            return "{}";
        }
    }

    private static List<String> extractJsonObjectArray(String json, String memberName) {
        JsonCursor cursor = new JsonCursor(json == null ? "" : json);
        List<String> out = new ArrayList<>();
        cursor.skipWhitespace();
        if (!cursor.consume('{')) return out;
        while (true) {
            cursor.skipWhitespace();
            if (cursor.consume('}')) return out;
            String key = cursor.readString();
            if (key == null) return out;
            cursor.skipWhitespace();
            if (!cursor.consume(':')) return out;
            cursor.skipWhitespace();
            if (memberName.equals(key) && cursor.consume('[')) {
                while (true) {
                    cursor.skipWhitespace();
                    if (cursor.consume(']')) return out;
                    if (cursor.peek() != '{') return out;
                    int start = cursor.pos;
                    cursor.skipValue();
                    out.add(json.substring(start, cursor.pos));
                    cursor.skipWhitespace();
                    if (cursor.consume(',')) continue;
                    cursor.consume(']');
                    return out;
                }
            }
            cursor.skipValue();
            cursor.skipWhitespace();
            if (cursor.consume(',')) continue;
            cursor.consume('}');
            return out;
        }
    }

    private static List<String> extractJsonStringArray(String json, String memberName) {
        JsonCursor cursor = new JsonCursor(json == null ? "" : json);
        List<String> out = new ArrayList<>();
        cursor.skipWhitespace();
        if (!cursor.consume('{')) return out;
        while (true) {
            cursor.skipWhitespace();
            if (cursor.consume('}')) return out;
            String key = cursor.readString();
            if (key == null) return out;
            cursor.skipWhitespace();
            if (!cursor.consume(':')) return out;
            cursor.skipWhitespace();
            if (memberName.equals(key) && cursor.peek() == '[') {
                try {
                    return cursor.readStringArray();
                } catch (IllegalArgumentException ignored) {
                    return new ArrayList<>();
                }
            }
            cursor.skipValue();
            cursor.skipWhitespace();
            if (cursor.consume(',')) continue;
            cursor.consume('}');
            return out;
        }
    }

    private static TaskProgressParams parseTaskProgressParams(String json) {
        JsonCursor cursor = new JsonCursor(json == null ? "" : json);
        TaskProgressParams params = new TaskProgressParams();
        cursor.skipWhitespace();
        if (!cursor.consume('{')) throw new IllegalArgumentException("params must be an object");
        while (true) {
            cursor.skipWhitespace();
            if (cursor.consume('}')) return params;
            String key = cursor.readString();
            if (key == null) throw new IllegalArgumentException("progress keys must be strings");
            cursor.skipWhitespace();
            if (!cursor.consume(':')) throw new IllegalArgumentException("missing progress separator");
            cursor.skipWhitespace();
            if ("goal".equals(key) || "current".equals(key)) {
                String value = cursor.readString();
                if (value == null) throw new IllegalArgumentException("progress text must be strings");
                if ("goal".equals(key)) params.goal = value;
                else {
                    params.current = value;
                    params.currentPresent = true;
                }
            } else if ("completed".equals(key)) {
                params.completed = cursor.readStringArray();
                params.completedPresent = true;
            } else if ("steps".equals(key)) {
                params.steps = readTaskProgressSteps(cursor);
                params.stepsPresent = true;
            } else if ("replan".equals(key)) {
                params.replan = cursor.readBoolean();
                params.replanPresent = true;
            } else {
                cursor.skipValue();
            }
            cursor.skipWhitespace();
            if (cursor.consume(',')) continue;
            if (cursor.consume('}')) return params;
            throw new IllegalArgumentException("malformed progress params");
        }
    }

    private static OpenUriParams parseOpenUriParams(String json) {
        JsonCursor cursor = new JsonCursor(json == null ? "" : json);
        OpenUriParams params = new OpenUriParams();
        cursor.skipWhitespace();
        if (!cursor.consume('{')) throw new OpenUriParamException("missing_uri");
        while (true) {
            cursor.skipWhitespace();
            if (cursor.consume('}')) break;
            String key = cursor.readString();
            if (key == null) throw new OpenUriParamException("invalid_uri");
            cursor.skipWhitespace();
            if (!cursor.consume(':')) throw new OpenUriParamException("invalid_uri");
            cursor.skipWhitespace();
            if ("uri".equals(key)) {
                params.uriPresent = true;
                params.uri = cursor.readString();
                if (params.uri == null) throw new OpenUriParamException("invalid_uri");
            } else if ("package".equals(key)) {
                params.packagePresent = true;
                params.packageName = cursor.readString();
                if (params.packageName == null) throw new OpenUriParamException("invalid_package");
            } else {
                cursor.skipValue();
            }
            cursor.skipWhitespace();
            if (cursor.consume(',')) continue;
            if (cursor.consume('}')) break;
            throw new OpenUriParamException("invalid_uri");
        }
        if (!params.uriPresent) throw new OpenUriParamException("missing_uri");
        return params;
    }

    private static String parseTaskCompletionMessage(String json) {
        JsonCursor cursor = new JsonCursor(json == null ? "" : json);
        cursor.skipWhitespace();
        if (!cursor.consume('{')) throw new IllegalArgumentException("params must be an object");
        String message = null;
        while (true) {
            cursor.skipWhitespace();
            if (cursor.consume('}')) {
                if (message == null) throw new IllegalArgumentException("message is required");
                return message;
            }
            String key = cursor.readString();
            if (key == null) throw new IllegalArgumentException("completion keys must be strings");
            if (!cursor.consume(':')) throw new IllegalArgumentException("missing completion separator");
            if ("message".equals(key)) {
                message = cursor.readString();
                if (message == null) throw new IllegalArgumentException("message must be a string");
            } else {
                cursor.skipValue();
            }
            cursor.skipWhitespace();
            if (cursor.consume(',')) continue;
            if (cursor.consume('}')) {
                if (message == null) throw new IllegalArgumentException("message is required");
                return message;
            }
            throw new IllegalArgumentException("malformed completion params");
        }
    }

    private static List<TaskProgressModel.Step> readTaskProgressSteps(JsonCursor cursor) {
        if (!cursor.consume('[')) throw new IllegalArgumentException("steps must be an array");
        List<TaskProgressModel.Step> steps = new ArrayList<>();
        while (true) {
            cursor.skipWhitespace();
            if (cursor.consume(']')) return steps;
            if (!cursor.consume('{')) throw new IllegalArgumentException("steps must contain objects");
            String text = null;
            String status = null;
            while (true) {
                cursor.skipWhitespace();
                if (cursor.consume('}')) break;
                String key = cursor.readString();
                if (key == null) throw new IllegalArgumentException("step keys must be strings");
                if (!cursor.consume(':')) throw new IllegalArgumentException("missing step separator");
                if ("text".equals(key) || "status".equals(key)) {
                    String value = cursor.readString();
                    if (value == null) throw new IllegalArgumentException("step fields must be strings");
                    if ("text".equals(key)) text = value;
                    else status = value;
                } else {
                    cursor.skipValue();
                }
                cursor.skipWhitespace();
                if (cursor.consume(',')) continue;
                if (cursor.consume('}')) break;
                throw new IllegalArgumentException("malformed step object");
            }
            steps.add(new TaskProgressModel.Step(text, status));
            cursor.skipWhitespace();
            if (cursor.consume(',')) continue;
            if (cursor.consume(']')) return steps;
            throw new IllegalArgumentException("malformed steps array");
        }
    }

    private static RemoteAccessConfig.Update parseRemoteAccessUpdate(String json) {
        JsonCursor cursor = new JsonCursor(json == null ? "" : json);
        RemoteAccessConfig.Update update = new RemoteAccessConfig.Update();
        cursor.skipWhitespace();
        if (!cursor.consume('{')) throw new IllegalArgumentException("body must be a JSON object");
        while (true) {
            cursor.skipWhitespace();
            if (cursor.consume('}')) return update;
            String key = cursor.readString();
            if (key == null) throw new IllegalArgumentException("object keys must be strings");
            cursor.skipWhitespace();
            if (!cursor.consume(':')) throw new IllegalArgumentException("missing ':' after " + key);
            cursor.skipWhitespace();
            if ("enabled".equals(key)) {
                update.enabled = cursor.readBoolean();
            } else if ("bindHost".equals(key)) {
                update.bindHost = cursor.readString();
                if (update.bindHost == null) throw new IllegalArgumentException("bindHost must be a string");
            } else if ("bindPort".equals(key) || "port".equals(key)) {
                update.port = cursor.readInteger();
            } else if ("allowedCidrs".equals(key)) {
                update.allowedCidrs = cursor.readStringArray();
            } else if ("requireAuth".equals(key)) {
                update.requireAuth = cursor.readBoolean();
            } else {
                cursor.skipValue();
            }
            cursor.skipWhitespace();
            if (cursor.consume(',')) continue;
            if (cursor.consume('}')) return update;
            throw new IllegalArgumentException("expected ',' or '}'");
        }
    }

    private static void parseJsonMembers(JsonCursor cursor, Map<String, String> out) {
        while (true) {
            cursor.skipWhitespace();
            if (cursor.consume('}')) return;
            String key = cursor.readString();
            if (key == null) return;
            cursor.skipWhitespace();
            if (!cursor.consume(':')) return;
            cursor.skipWhitespace();
            if ("selector".equals(key) && cursor.peek() == '{') {
                cursor.consume('{');
                parseJsonMembers(cursor, out);
            } else if (cursor.peek() == '{' || cursor.peek() == '[') {
                // Envelope members such as `params` may precede scalar
                // correlation metadata. Consume the complete nested value so
                // parsing resumes at the next top-level member (`actionId`,
                // `timeoutMs`, ...), instead of mistaking the nested closing
                // brace for the end of this object.
                cursor.skipValue();
            } else {
                String value = cursor.readValue();
                if (value != null) out.put(key, value);
            }
            cursor.skipWhitespace();
            if (cursor.consume(',')) continue;
            cursor.consume('}');
            return;
        }
    }

    private static int intParam(Map<String, String> params, String key, int fallback) {
        try {
            return Integer.parseInt(params.getOrDefault(key, String.valueOf(fallback)));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static Point pointParam(Map<String, String> params) {
        int x = intParam(params, "x", -1);
        int y = intParam(params, "y", -1);
        if (x >= 0 && y >= 0) return new Point(x, y);

        String bounds = params.getOrDefault("bounds", "");
        String[] parts = bounds.split(",");
        if (parts.length != 4) return null;
        try {
            int left = Integer.parseInt(parts[0].trim());
            int top = Integer.parseInt(parts[1].trim());
            int right = Integer.parseInt(parts[2].trim());
            int bottom = Integer.parseInt(parts[3].trim());
            if (right < left || bottom < top) return null;
            return new Point((left + right) / 2, (top + bottom) / 2);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static boolean boolParam(Map<String, String> params, String key, boolean fallback) {
        String value = params.get(key);
        if (value == null) return fallback;
        return "1".equals(value) || "true".equalsIgnoreCase(value) || "yes".equalsIgnoreCase(value);
    }

    private static long longParam(Map<String, String> params, String key, long fallback) {
        try {
            return Long.parseLong(params.getOrDefault(key, String.valueOf(fallback)));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static String stripJsonObjectFields(String json, String... names) {
        JsonCursor cursor = new JsonCursor(json == null ? "" : json);
        StringBuilder out = new StringBuilder("{");
        boolean first = true;
        cursor.skipWhitespace();
        if (!cursor.consume('{')) return "{}";
        while (true) {
            cursor.skipWhitespace();
            if (cursor.consume('}')) break;
            int memberStart = cursor.pos;
            String key = cursor.readString();
            if (key == null) break;
            cursor.skipWhitespace();
            if (!cursor.consume(':')) break;
            cursor.skipValue();
            int memberEnd = cursor.pos;
            boolean strip = false;
            for (String name : names) {
                if (name.equals(key)) {
                    strip = true;
                    break;
                }
            }
            if (!strip) {
                if (!first) out.append(",");
                out.append(json, memberStart, memberEnd);
                first = false;
            }
            cursor.skipWhitespace();
            if (cursor.consume(',')) continue;
            cursor.consume('}');
            break;
        }
        out.append("}");
        return out.toString();
    }

    private static String digest(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] bytes = md.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                int v = b & 0xff;
                if (v < 0x10) {
                    out.append('0');
                }
                out.append(Integer.toHexString(v));
            }
            return out.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static Response json(int status, String body) {
        return new Response(status + " " + (status == 200 ? "OK" : "ERROR"), "application/json", body.getBytes(StandardCharsets.UTF_8));
    }

    private static Response bytes(int status, String contentType, byte[] body) {
        return new Response(status + " " + (status == 200 ? "OK" : "ERROR"), contentType, body);
    }

    private static Response bytes(int status, String contentType, byte[] body, Map<String, String> headers) {
        return new Response(status + " " + (status == 200 ? "OK" : "ERROR"), contentType, body, headers);
    }

    private static final class JsonCursor {
        final String text;
        int pos;

        JsonCursor(String text) {
            this.text = text;
        }

        void skipWhitespace() {
            while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) pos++;
        }

        char peek() {
            return pos < text.length() ? text.charAt(pos) : '\0';
        }

        boolean consume(char expected) {
            skipWhitespace();
            if (pos < text.length() && text.charAt(pos) == expected) {
                pos++;
                return true;
            }
            return false;
        }

        String readString() {
            skipWhitespace();
            if (pos >= text.length() || text.charAt(pos) != '"') return null;
            pos++;
            StringBuilder out = new StringBuilder();
            while (pos < text.length()) {
                char c = text.charAt(pos++);
                if (c == '"') return out.toString();
                if (c == '\\' && pos < text.length()) {
                    char e = text.charAt(pos++);
                    switch (e) {
                        case '"': out.append('"'); break;
                        case '\\': out.append('\\'); break;
                        case '/': out.append('/'); break;
                        case 'b': out.append('\b'); break;
                        case 'f': out.append('\f'); break;
                        case 'n': out.append('\n'); break;
                        case 'r': out.append('\r'); break;
                        case 't': out.append('\t'); break;
                        case 'u':
                            if (pos + 4 <= text.length()) {
                                try {
                                    out.append((char) Integer.parseInt(text.substring(pos, pos + 4), 16));
                                    pos += 4;
                                } catch (NumberFormatException ignored) {
                                }
                            }
                            break;
                        default:
                            out.append(e);
                    }
                } else {
                    out.append(c);
                }
            }
            return out.toString();
        }

        String readValue() {
            skipWhitespace();
            if (peek() == '"') return readString();
            int start = pos;
            while (pos < text.length()) {
                char c = text.charAt(pos);
                if (c == ',' || c == '}' || Character.isWhitespace(c)) break;
                pos++;
            }
            if (start == pos) return "";
            String value = text.substring(start, pos);
            return "null".equals(value) ? "" : value;
        }

        Boolean readBoolean() {
            String value = readValue();
            if ("true".equals(value)) return true;
            if ("false".equals(value)) return false;
            throw new IllegalArgumentException("expected boolean");
        }

        Integer readInteger() {
            String value = readValue();
            try {
                return Integer.parseInt(value);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("expected integer");
            }
        }

        List<String> readStringArray() {
            skipWhitespace();
            if (!consume('[')) throw new IllegalArgumentException("expected string array");
            List<String> out = new ArrayList<>();
            while (true) {
                skipWhitespace();
                if (consume(']')) return out;
                String value = readString();
                if (value == null) throw new IllegalArgumentException("array values must be strings");
                out.add(value);
                skipWhitespace();
                if (consume(',')) continue;
                if (consume(']')) return out;
                throw new IllegalArgumentException("expected ',' or ']'");
            }
        }

        void skipValue() {
            skipWhitespace();
            char c = peek();
            if (c == '"') {
                readString();
                return;
            }
            if (c == '{') {
                pos++;
                int depth = 1;
                while (pos < text.length() && depth > 0) {
                    char next = peek();
                    if (next == '"') {
                        readString();
                    } else {
                        pos++;
                        if (next == '{') depth++;
                        else if (next == '}') depth--;
                    }
                }
                return;
            }
            if (c == '[') {
                pos++;
                int depth = 1;
                while (pos < text.length() && depth > 0) {
                    char next = peek();
                    if (next == '"') {
                        readString();
                    } else {
                        pos++;
                        if (next == '[') depth++;
                        else if (next == ']') depth--;
                    }
                }
                return;
            }
            readValue();
        }
    }

    private static final class SearchOptions {
        final String needle;
        final boolean exact;
        final String field;
        final boolean clickableOnly;
        final boolean visibleOnly;

        SearchOptions(String needle, boolean exact, String field, boolean clickableOnly, boolean visibleOnly) {
            this.needle = needle == null ? "" : needle.toLowerCase(Locale.ROOT);
            this.exact = exact;
            this.field = field == null ? "any" : field;
            this.clickableOnly = clickableOnly;
            this.visibleOnly = visibleOnly;
        }

        static SearchOptions from(Map<String, String> params) {
            return new SearchOptions(
                    params.getOrDefault("text", ""),
                    boolParam(params, "exact", false),
                    params.getOrDefault("field", "any"),
                    boolParam(params, "clickableOnly", false),
                    boolParam(params, "visibleOnly", true));
        }
    }

    private static final class Match {
        final AccessibilityNodeInfo node;
        final TargetRef target;
        final Rect bounds;
        final String text;
        final String desc;
        final String viewId;
        final String className;
        final boolean clickable;
        final boolean editable;
        final boolean focused;

        private Match(AccessibilityNodeInfo node, TargetRef target, Rect bounds, String text, String desc, String viewId, String className, boolean clickable, boolean editable, boolean focused) {
            this.node = AccessibilityNodeInfo.obtain(node);
            this.target = target;
            this.bounds = bounds;
            this.text = text;
            this.desc = desc;
            this.viewId = viewId;
            this.className = className;
            this.clickable = clickable;
            this.editable = editable;
            this.focused = focused;
        }

        static Match from(AccessibilityNodeInfo node) {
            return from(node, null);
        }

        static Match from(AccessibilityNodeInfo node, TargetRef target) {
            Rect bounds = new Rect();
            node.getBoundsInScreen(bounds);
            return new Match(node, target, bounds, str(node.getText()), str(node.getContentDescription()), str(node.getViewIdResourceName()), str(node.getClassName()), node.isClickable(), node.isEditable(), node.isFocused());
        }

        int centerX() {
            return (bounds.left + bounds.right) / 2;
        }

        int centerY() {
            return (bounds.top + bounds.bottom) / 2;
        }

        void recycle() {
            node.recycle();
        }

        String toJson(boolean redact) {
            return "{" +
                    "\"text\":\"" + escape(filter(text, redact)) + "\"," +
                    "\"desc\":\"" + escape(filter(desc, redact)) + "\"," +
                    "\"viewId\":\"" + escape(viewId) + "\"," +
                    "\"className\":\"" + escape(className) + "\"," +
                    "\"clickable\":" + clickable + "," +
                    "\"editable\":" + editable + "," +
                    "\"focused\":" + focused + "," +
                    "\"bounds\":\"" + boundsString(bounds) + "\"," +
                    "\"centerX\":" + centerX() + "," +
                    "\"centerY\":" + centerY() +
                    (target == null ? "" : ",\"target\":" + target.toJson()) +
                    "}";
        }
    }

    private static final class AppEntry {
        final String label;
        final String packageName;
        final String activity;
        final String component;
        final boolean system;
        final boolean enabled;
        final boolean launchable;

        AppEntry(String label, String packageName, String activity, String component, boolean system, boolean enabled, boolean launchable) {
            this.label = label == null ? "" : label;
            this.packageName = packageName == null ? "" : packageName;
            this.activity = activity == null ? "" : activity;
            this.component = component == null ? "" : component;
            this.system = system;
            this.enabled = enabled;
            this.launchable = launchable;
        }

        String toJson() {
            return "{" +
                    "\"label\":\"" + escape(label) + "\"," +
                    "\"package\":\"" + escape(packageName) + "\"," +
                    "\"activity\":\"" + escape(activity) + "\"," +
                    "\"component\":\"" + escape(component) + "\"," +
                    "\"system\":" + system + "," +
                    "\"enabled\":" + enabled + "," +
                    "\"launchable\":" + launchable +
                    "}";
        }

    }

    private static final class ClickResult {
        final boolean ok;
        final String strategy;

        ClickResult(boolean ok, String strategy) {
            this.ok = ok;
            this.strategy = strategy;
        }
    }

    private static final class OpenUriParams {
        String uri;
        boolean uriPresent;
        String packageName;
        boolean packagePresent;
    }

    private static final class OpenUriParamException extends IllegalArgumentException {
        final String code;

        OpenUriParamException(String code) {
            super(code);
            this.code = code;
        }
    }

    private static final class TaskProgressParams {
        String goal = "";
        String current = "";
        List<String> completed = new ArrayList<>();
        List<TaskProgressModel.Step> steps = new ArrayList<>();
        boolean completedPresent;
        boolean currentPresent;
        boolean stepsPresent;
        boolean replan;
        boolean replanPresent;
    }

    private static final class Point {
        final int x;
        final int y;

        Point(int x, int y) {
            this.x = x;
            this.y = y;
        }
    }

    private static final class Counter {
        final int max;
        int count;
        boolean truncated;

        Counter(int max) {
            this.max = Math.max(1, max);
        }
    }

    private static final class Response {
        final String status;
        final String contentType;
        final byte[] body;
        final Map<String, String> headers;

        Response(String status, String contentType, byte[] body) {
            this(status, contentType, body, new LinkedHashMap<>());
        }

        Response(String status, String contentType, byte[] body, Map<String, String> headers) {
            this.status = status;
            this.contentType = contentType;
            this.body = body;
            this.headers = headers == null ? new LinkedHashMap<>() : headers;
        }
    }

    private static final class UiTreeSnapshot {
        final long treeVersion;
        final long captureBeginEventSeq;
        final long captureEndEventSeq;
        final long captureBeginElapsedRealtimeMs;
        final long captureEndElapsedRealtimeMs;
        final String capturedAt;
        final String reason;
        final String actionId;
        final String currentAppJson;
        final String treeJson;
        final String treeDigest;
        final String errorCode;
        final String serviceEpoch;
        final boolean sensitiveUi;

        private UiTreeSnapshot(long treeVersion, long captureBeginEventSeq, long captureEndEventSeq,
                               long captureBeginElapsedRealtimeMs, long captureEndElapsedRealtimeMs,
                               String capturedAt, String reason, String actionId, String currentAppJson,
                               String treeJson, String treeDigest, String errorCode, String serviceEpoch,
                               boolean sensitiveUi) {
            this.treeVersion = treeVersion;
            this.captureBeginEventSeq = captureBeginEventSeq;
            this.captureEndEventSeq = captureEndEventSeq;
            this.captureBeginElapsedRealtimeMs = captureBeginElapsedRealtimeMs;
            this.captureEndElapsedRealtimeMs = captureEndElapsedRealtimeMs;
            this.capturedAt = capturedAt == null ? "" : capturedAt;
            this.reason = reason == null ? "" : reason;
            this.actionId = actionId == null ? "" : actionId;
            this.currentAppJson = currentAppJson == null ? "{}" : currentAppJson;
            this.treeJson = treeJson == null ? "{}" : treeJson;
            this.treeDigest = treeDigest == null ? "" : treeDigest;
            this.errorCode = errorCode == null ? "" : errorCode;
            this.serviceEpoch = serviceEpoch == null ? "" : serviceEpoch;
            this.sensitiveUi = sensitiveUi;
        }

        static UiTreeSnapshot success(long treeVersion, long captureBeginEventSeq, long captureEndEventSeq,
                                      long captureBeginElapsedRealtimeMs, long captureEndElapsedRealtimeMs,
                                      String capturedAt, String reason, String actionId, String currentAppJson,
                                      String treeJson, String treeDigest, String serviceEpoch, boolean sensitiveUi) {
            return new UiTreeSnapshot(treeVersion, captureBeginEventSeq, captureEndEventSeq,
                    captureBeginElapsedRealtimeMs, captureEndElapsedRealtimeMs, capturedAt, reason, actionId,
                    currentAppJson, treeJson, treeDigest, "", serviceEpoch, sensitiveUi);
        }

        static UiTreeSnapshot error(long treeVersion, long captureBeginEventSeq, long captureEndEventSeq,
                                    long captureBeginElapsedRealtimeMs, long captureEndElapsedRealtimeMs,
                                    String capturedAt, String reason, String errorCode, String serviceEpoch,
                                    boolean sensitiveUi) {
            return new UiTreeSnapshot(treeVersion, captureBeginEventSeq, captureEndEventSeq,
                    captureBeginElapsedRealtimeMs, captureEndElapsedRealtimeMs, capturedAt, reason, "", "{}", "{}", "",
                    errorCode, serviceEpoch, sensitiveUi);
        }

        boolean ok() {
            return errorCode.isEmpty();
        }

        String errorJson(boolean settled, boolean timedOut) {
            return "{\"type\":\"event\",\"event\":\"ui.tree\",\"treeVersion\":" + treeVersion +
                    ",\"eventSeq\":" + captureEndEventSeq +
                    metadataJson() +
                    ",\"capturedAt\":\"" + escape(capturedAt) +
                    "\",\"actionId\":\"" + escape(actionId) +
                    "\",\"reason\":\"" + escape(reason) +
                    "\",\"settled\":" + settled + ",\"timedOut\":" + timedOut +
                    ",\"changed\":false,\"treeDigest\":\"\",\"ok\":false,\"code\":\"" +
                    escape(errorCode) + "\"}";
        }

        String toEventJson(boolean settled, boolean timedOut, boolean changed) {
            return "{\"type\":\"event\",\"event\":\"ui.tree\",\"treeVersion\":" + treeVersion +
                    ",\"eventSeq\":" + captureEndEventSeq +
                    metadataJson() +
                    ",\"capturedAt\":\"" + escape(capturedAt) +
                    "\",\"actionId\":\"" + escape(actionId) +
                    "\",\"reason\":\"" + escape(reason) +
                    "\",\"settled\":" + settled +
                    ",\"timedOut\":" + timedOut +
                    ",\"changed\":" + changed +
                    ",\"treeDigest\":\"" + escape(treeDigest) +
                    "\",\"currentApp\":" + currentAppJson +
                    "," + treeJson.substring(1);
        }

        String toObservationTreeJson() {
            return "{\"ok\":true,\"treeVersion\":" + treeVersion + metadataJson() +
                    ",\"capturedAt\":\"" + escape(capturedAt) +
                    "\",\"treeDigest\":\"" + escape(treeDigest) +
                    "\",\"currentApp\":" + currentAppJson + "," + treeJson.substring(1);
        }

        private String metadataJson() {
            return ",\"serviceEpoch\":\"" + escape(serviceEpoch) +
                    "\",\"captureBeginEventSeq\":" + captureBeginEventSeq +
                    ",\"captureEndEventSeq\":" + captureEndEventSeq +
                    ",\"captureBeginElapsedRealtimeMs\":" + captureBeginElapsedRealtimeMs +
                    ",\"captureEndElapsedRealtimeMs\":" + captureEndElapsedRealtimeMs;
        }
    }

    private void registerWsSession(WsSession session) {
        synchronized (uiTreeStateLock) {
            session.latestRelevantEventSeq = uiEventSeq;
            session.latestRelevantEventElapsedRealtimeMs = lastRelevantUiEventAt;
            session.lastDirtySentSeq = uiEventSeq;
        }
        synchronized (wsSessionsLock) {
            wsSessions.add(session);
            activeWsSessions = wsSessions.size();
        }
        refreshConnectionStatusOverlay();
    }

    private void attachTargetHistory(WsSession session) {
        if (session == null || session.sessionTokenId.isEmpty()) return;
        String contextId = "token:" + session.sessionTokenId;
        if (contextId.equals(session.targetHistoryContextId)) return;
        if (!session.targetHistoryContextId.isEmpty()) {
            targetHistoryStore.disconnect(session.targetHistoryContextId, SystemClock.elapsedRealtime());
        }
        session.targetHistoryContextId = contextId;
        targetHistoryStore.connect(contextId, SystemClock.elapsedRealtime());
    }

    private void unregisterWsSession(WsSession session) {
        if (session == null) {
            return;
        }
        synchronized (wsSessionsLock) {
            if (!wsSessions.remove(session)) return;
            activeWsSessions = wsSessions.size();
        }
        session.closeQuietly();
        ConnectionStatusOverlay overlay = connectionStatusOverlay;
        if (overlay != null) overlay.releaseTaskProgress(session);
        if (!session.targetHistoryContextId.isEmpty()) {
            targetHistoryStore.disconnect(session.targetHistoryContextId, SystemClock.elapsedRealtime());
            session.targetHistoryContextId = "";
        }
        synchronized (wsSessionsLock) {
            String contextId = session.sessionTokenId.isEmpty() ? "local" : "token:" + session.sessionTokenId;
            boolean remaining = false;
            for (WsSession candidate : wsSessions) {
                if (!candidate.closed && candidate.sessionTokenId.equals(session.sessionTokenId)) remaining = true;
            }
            if (!remaining) {
                synchronized (controlOwnership) {
                    controlOwnership.release(contextId);
                    taskLifecycle.invalidate(contextId);
                }
            }
        }
        refreshConnectionStatusOverlay();
    }

    private void refreshConnectionStatusOverlay() {
        if (running) ControlActionReceiver.updateNotification(this, controlOwnership.stopped());
        ConnectionStatusOverlay overlay = connectionStatusOverlay;
        if (overlay == null) {
            return;
        }
        boolean hasAuthenticatedSession = false;
        synchronized (wsSessionsLock) {
            for (WsSession candidate : wsSessions) {
                if (candidate.authenticated && !candidate.closed) {
                    hasAuthenticatedSession = true;
                    break;
                }
            }
        }
        overlay.setConnected(hasAuthenticatedSession && !controlOwnership.stopped());
    }

    private void noteControlActivity(String summary) {
        ConnectionStatusOverlay overlay = connectionStatusOverlay;
        if (overlay != null) {
            overlay.noteControlActivity(summary, activePresentationGuard());
        }
    }

    private void noteObservation(String logicalId) {
        ConnectionStatusOverlay overlay = connectionStatusOverlay;
        if (overlay != null) overlay.showObservation(logicalId);
    }

    private void showPointGesture(int x, int y) {
        ConnectionStatusOverlay overlay = connectionStatusOverlay;
        if (overlay == null) return;
        java.util.function.BooleanSupplier guard = activePresentationGuard();
        requestVisualCue.set(() -> overlay.showAcceptedAction(AgentVisualModel.GLOVE_POSE_POINT,
                x, y, x, y, 0, guard));
    }

    private void showSwipeGesture(int x1, int y1, int x2, int y2, int durationMs) {
        ConnectionStatusOverlay overlay = connectionStatusOverlay;
        if (overlay == null) return;
        java.util.function.BooleanSupplier guard = activePresentationGuard();
        requestVisualCue.set(() -> overlay.showAcceptedAction(AgentVisualModel.GLOVE_POSE_OPEN_PALM,
                x1, y1, x2, y2, durationMs, guard));
    }

    private void showBackGesture() {
        ConnectionStatusOverlay overlay = connectionStatusOverlay;
        if (overlay == null) return;
        Rect screen = screenBounds();
        java.util.function.BooleanSupplier guard = activePresentationGuard();
        requestVisualCue.set(() -> overlay.showAcceptedAction(AgentVisualModel.GLOVE_POSE_BACK_LEFT,
                Math.round(screen.right * .82f), screen.centerY(), Math.round(screen.right * .22f),
                screen.centerY(), 420, guard));
    }

    private void removeWsSession(WsSession session) {
        unregisterWsSession(session);
    }

    private UiEventClassification classifyUiEvent(AccessibilityEvent event) {
        int eventType = event.getEventType();
        String packageName = str(event.getPackageName());
        String className = str(event.getClassName());
        if ("com.android.systemui".equals(packageName)
                && eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            return UiEventClassification.noise(packageName, className);
        }
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            return UiEventClassification.major(packageName, className);
        }
        return UiEventClassification.relevant(packageName, className);
    }

    private static final class UiEventClassification {
        final int kind;
        final String packageName;
        final String className;

        UiEventClassification(int kind, String packageName, String className) {
            this.kind = kind;
            this.packageName = packageName == null ? "" : packageName;
            this.className = className == null ? "" : className;
        }

        static UiEventClassification major(String packageName, String className) {
            return new UiEventClassification(UI_EVENT_MAJOR, packageName, className);
        }

        static UiEventClassification relevant(String packageName, String className) {
            return new UiEventClassification(UI_EVENT_RELEVANT, packageName, className);
        }

        static UiEventClassification noise(String packageName, String className) {
            return new UiEventClassification(UI_EVENT_NOISE, packageName, className);
        }
    }

    private static final class WsSession {
        final Socket socket;
        final OutputStream out;
        final Object writeLock = new Object();
        final SessionOperationQueue operations;
        volatile boolean authenticated;
        volatile boolean closed;
        volatile String sessionToken = "";
        volatile String sessionTokenId = "";
        volatile String targetHistoryContextId = "";
        volatile String lastTreeDigest = "";
        volatile long latestRelevantEventSeq;
        volatile long latestRelevantEventElapsedRealtimeMs;
        volatile long lastDirtySentSeq;
        volatile long lastControlActivityElapsedRealtimeMs;

        WsSession(Socket socket, OutputStream out) {
            this.socket = socket;
            this.out = out;
            this.operations = new SessionOperationQueue(8, failure -> closeQuietly());
            this.lastControlActivityElapsedRealtimeMs = SystemClock.elapsedRealtime();
        }

        void touchControlActivity() {
            lastControlActivityElapsedRealtimeMs = SystemClock.elapsedRealtime();
        }

        void sendText(String json) throws IOException {
            synchronized (writeLock) {
                if (closed) {
                    return;
                }
                out.write(WebSocketProtocol.encodeTextFrame(json));
                out.flush();
            }
        }

        void sendFrame(byte[] frame) throws IOException {
            synchronized (writeLock) {
                if (closed) {
                    return;
                }
                out.write(frame);
                out.flush();
            }
        }

        void sendClose(int code, String reason) throws IOException {
            synchronized (writeLock) {
                if (closed) {
                    return;
                }
                out.write(WebSocketProtocol.encodeClose(code, reason));
                out.flush();
            }
        }

        void closeFromPeer() throws IOException {
            // Publish cancellation before a possibly blocked response writer can delay the ACK.
            closed = true;
            operations.close();
            Thread deadline = new Thread(() -> {
                try { Thread.sleep(100L); }
                catch (InterruptedException finished) { Thread.currentThread().interrupt(); }
                finally { HenyoAccessibilityService.closeQuietly(socket); }
            }, "henyo-ws-close");
            deadline.setDaemon(true);
            deadline.start();
            try {
                synchronized (writeLock) {
                    out.write(WebSocketProtocol.encodeClose(1000, "bye"));
                    out.flush();
                }
            } finally {
                HenyoAccessibilityService.closeQuietly(socket);
                deadline.interrupt();
            }
        }

        void closeQuietly() {
            closed = true;
            operations.close();
            HenyoAccessibilityService.closeQuietly(socket);
        }
    }

    private static final class WsCallResult {
        final String id;
        final boolean ok;
        final String resultJson;
        final String code;
        final String message;
        final long durationMs;
        final String outcome;

        private WsCallResult(String id, boolean ok, String resultJson, String code, String message, long durationMs) {
            this(id, ok, resultJson, code, message, durationMs, "");
        }

        private WsCallResult(String id, boolean ok, String resultJson, String code, String message,
                long durationMs, String outcome) {
            this.id = id == null ? "" : id;
            this.ok = ok;
            this.resultJson = resultJson == null || resultJson.isEmpty() ? "{}" : resultJson;
            this.code = code == null ? "" : code;
            this.message = message == null ? "" : message;
            this.durationMs = durationMs;
            this.outcome = outcome;
        }

        static WsCallResult ok(String id, String resultJson, long durationMs) {
            return new WsCallResult(id, true, resultJson, "", "", durationMs);
        }

        static WsCallResult error(String id, String code, String message, long durationMs) {
            return new WsCallResult(id, false, "{}", code, message, durationMs, "not_applied");
        }

        static WsCallResult failure(String id, String code, String outcome, long durationMs) {
            return new WsCallResult(id, false, "{}", code, code, durationMs, outcome);
        }

        static WsCallResult workflow(String id, ConditionalWorkflow.Result result, long durationMs) {
            return new WsCallResult(id, result.completed(), result.toJson(), result.code, result.code, durationMs,
                    result.completed() ? "" : result.outcome());
        }

        private String partialResultJson() { return "{}".equals(resultJson) ? "" : ",\"result\":" + resultJson; }

        private String outcomeJson() {
            return outcome.isEmpty() ? "" : ",\"outcome\":\"" + escape(outcome) + "\"";
        }

        String toFrameJson() {
            if (ok) {
                return "{\"type\":\"result\",\"id\":\"" + escape(id) + "\",\"ok\":true,\"result\":" +
                        resultJson + ",\"durationMs\":" + durationMs + "}";
            }
            return "{\"type\":\"error\",\"id\":\"" + escape(id) + "\",\"ok\":false,\"code\":\"" +
                    escape(code) + "\",\"message\":\"" + escape(message) + "\",\"durationMs\":" + durationMs + outcomeJson() + partialResultJson() + "}";
        }

        String toStepJson() {
            if (ok) {
                return "{\"id\":\"" + escape(id) + "\",\"ok\":true,\"result\":" + resultJson +
                        ",\"durationMs\":" + durationMs + "}";
            }
            return "{\"id\":\"" + escape(id) + "\",\"ok\":false,\"code\":\"" + escape(code) +
                    "\",\"message\":\"" + escape(message) + "\",\"durationMs\":" + durationMs + outcomeJson() + partialResultJson() + "}";
        }
    }

    private static final class ScreenshotCapture {
        byte[] bytes;
        String error;
        String captureId = "";
        String captureMode = "unknown";
        String packageName = "";
        String boundsSource = "unavailable";
        int displayId = Display.DEFAULT_DISPLAY;
        int windowId = -1;
        int targetWindowId = -1;
        int imageWidth;
        int imageHeight;
        int displayWidth;
        int displayHeight;
        boolean displayMetricsCertain;
        Rect captureBounds;
        Rect targetBounds = new Rect();
        CaptureCoordinateMapping mapping;
        long timestampElapsedRealtimeMs;
        long beginElapsedRealtimeMs;
        long endElapsedRealtimeMs;

        String coordinateJson() {
            if (mapping == null) {
                return "{\"captureId\":\"" + escape(captureId) + "\",\"mappingCertain\":false}";
            }
            return mapping.toJson();
        }

        Map<String, String> httpHeaders() {
            Map<String, String> headers = new LinkedHashMap<>();
            if (mapping == null) return headers;
            headers.put("X-Henyo-Capture-Id", mapping.captureId);
            headers.put("X-Henyo-Coordinate-Space", "screenshot");
            headers.put("X-Henyo-Image-Size", mapping.imageWidth + "x" + mapping.imageHeight);
            headers.put("X-Henyo-Display-Size", mapping.displayWidth + "x" + mapping.displayHeight);
            headers.put("X-Henyo-Capture-Bounds", mapping.bounds.left + "," + mapping.bounds.top + "," +
                    mapping.bounds.right + "," + mapping.bounds.bottom);
            headers.put("X-Henyo-Capture-Scale", mapping.scaleX + "," + mapping.scaleY);
            headers.put("X-Henyo-Mapping-Certain", Boolean.toString(mapping.certain));
            if (mapping.windowId >= 0) headers.put("X-Henyo-Window-Id", Integer.toString(mapping.windowId));
            headers.put("X-Henyo-Display-Id", Integer.toString(mapping.displayId));
            if (!mapping.packageName.isEmpty()) headers.put("X-Henyo-Target-Package", mapping.packageName);
            headers.put("X-Henyo-Target-Bounds", mapping.targetBounds.left + "," + mapping.targetBounds.top + "," +
                    mapping.targetBounds.right + "," + mapping.targetBounds.bottom);
            return headers;
        }
    }

    private static final class CaptureCoordinateMapping {
        final String captureId;
        final String captureMode;
        final String packageName;
        final int displayId;
        final int windowId;
        final int imageWidth;
        final int imageHeight;
        final int displayWidth;
        final int displayHeight;
        final Rect bounds;
        final Rect targetBounds;
        final double scaleX;
        final double scaleY;
        final boolean certain;
        final String boundsSource;
        final long createdElapsedRealtimeMs;

        CaptureCoordinateMapping(String captureId, String captureMode, String packageName,
                                 int displayId, int windowId,
                                 int imageWidth, int imageHeight, int displayWidth, int displayHeight,
                                 Rect bounds, double scaleX, double scaleY, boolean certain,
                                 String boundsSource, Rect targetBounds, long createdElapsedRealtimeMs) {
            this.captureId = captureId;
            this.captureMode = captureMode;
            this.packageName = packageName == null ? "" : packageName;
            this.displayId = displayId;
            this.windowId = windowId;
            this.imageWidth = imageWidth;
            this.imageHeight = imageHeight;
            this.displayWidth = displayWidth;
            this.displayHeight = displayHeight;
            this.bounds = new Rect(bounds);
            this.targetBounds = targetBounds == null ? new Rect() : new Rect(targetBounds);
            this.scaleX = scaleX;
            this.scaleY = scaleY;
            this.certain = certain;
            this.boundsSource = boundsSource;
            this.createdElapsedRealtimeMs = createdElapsedRealtimeMs;
        }

        String toJson() {
            return "{\"captureId\":\"" + escape(captureId) + "\",\"coordinateSpace\":\"screenshot\"" +
                    ",\"captureMode\":\"" + escape(captureMode) + "\",\"displayId\":" + displayId +
                    ",\"package\":\"" + escape(packageName) + "\"" +
                    ",\"windowId\":" + (windowId >= 0 ? Integer.toString(windowId) : "null") +
                    ",\"imageWidth\":" + imageWidth + ",\"imageHeight\":" + imageHeight +
                    ",\"displayWidth\":" + displayWidth + ",\"displayHeight\":" + displayHeight +
                    ",\"captureBoundsInScreen\":{\"left\":" + bounds.left + ",\"top\":" + bounds.top +
                    ",\"right\":" + bounds.right + ",\"bottom\":" + bounds.bottom + "}" +
                    ",\"targetBoundsInScreen\":{\"left\":" + targetBounds.left + ",\"top\":" + targetBounds.top +
                    ",\"right\":" + targetBounds.right + ",\"bottom\":" + targetBounds.bottom + "}" +
                    ",\"scaleX\":" + scaleX + ",\"scaleY\":" + scaleY +
                    ",\"mappingCertain\":" + certain + ",\"boundsSource\":\"" + escape(boundsSource) + "\"}";
        }
    }

    private static final class CoordinateResolution {
        final boolean ok;
        final boolean transformed;
        final int x;
        final int y;
        final String error;
        final TargetRef target;

        private CoordinateResolution(boolean ok, boolean transformed, TargetRef target,
                                     int x, int y, String error) {
            this.ok = ok;
            this.transformed = transformed;
            this.x = x;
            this.y = y;
            this.error = error;
            this.target = target;
        }

        static CoordinateResolution screen(TargetRef target, int x, int y) {
            return new CoordinateResolution(true, false, target, x, y, "");
        }

        static CoordinateResolution transformed(TargetRef target, int x, int y) {
            return new CoordinateResolution(true, true, target, x, y, "");
        }

        static CoordinateResolution error(String error) {
            return new CoordinateResolution(false, false, null, 0, 0, error);
        }

        boolean sameTarget(CoordinateResolution other) {
            return other != null && target != null && other.target != null
                    && target.windowId == other.target.windowId
                    && target.displayId == other.target.displayId
                    && target.packageName.equals(other.target.packageName);
        }

        String resultMetadata() {
            return transformed ? ",\"coordinateSpace\":\"screenshot\",\"screenX\":" + x +
                    ",\"screenY\":" + y : "";
        }
    }

    private static final class ScreenshotPixels {
        final byte[] bytes;
        final int width;
        final int height;
        final long timestamp;
        final String error;

        ScreenshotPixels(byte[] bytes, int width, int height, long timestamp, String error) {
            this.bytes = bytes; this.width = width; this.height = height;
            this.timestamp = timestamp; this.error = error;
        }

        static ScreenshotPixels failure(String error) {
            return new ScreenshotPixels(null, 0, 0, 0, error);
        }
    }

    private static final class ScreenshotCallback implements TakeScreenshotCallback {
        private final CaptureCompletion<ScreenshotPixels> completion;
        private final Runnable onCaptured;
        private final java.util.function.LongConsumer acquired, copied, encoded;

        ScreenshotCallback(CaptureCompletion<ScreenshotPixels> completion, Runnable onCaptured) {
            this(completion, onCaptured, ignored -> {}, ignored -> {}, ignored -> {});
        }

        ScreenshotCallback(CaptureCompletion<ScreenshotPixels> completion, Runnable onCaptured,
                java.util.function.LongConsumer acquired, java.util.function.LongConsumer copied,
                java.util.function.LongConsumer encoded) {
            this.completion = completion; this.onCaptured = onCaptured;
            this.acquired = acquired; this.copied = copied; this.encoded = encoded;
        }

        @Override
        public void onSuccess(ScreenshotResult screenshot) {
            acquired.accept(System.nanoTime());
            HardwareBuffer buffer = null;
            Bitmap hardwareBitmap = null;
            Bitmap bitmap = null;
            try {
                buffer = screenshot.getHardwareBuffer();
                if (completion.isDone()) return;
                hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.getColorSpace());
                if (hardwareBitmap == null) {
                    completion.complete(ScreenshotPixels.failure("bitmap_wrap_failed"));
                    return;
                }
                long copyStarted = System.nanoTime();
                try { bitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false); }
                finally { copied.accept(System.nanoTime() - copyStarted); }
                if (bitmap == null) {
                    completion.complete(ScreenshotPixels.failure("bitmap_copy_failed"));
                    return;
                }
                // The hardware buffer may still be backed by compositor state.
                // Keep the indicator suppressed until pixels are fixed in a
                // CPU bitmap, then restore it before the slower PNG encoding.
                onCaptured.run();
                if (completion.isDone()) return;
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                long encodeStarted = System.nanoTime();
                boolean compressed;
                try { compressed = bitmap.compress(Bitmap.CompressFormat.PNG, 100, out); }
                finally { encoded.accept(System.nanoTime() - encodeStarted); }
                if (!compressed) {
                    completion.complete(ScreenshotPixels.failure("png_encoding_failed"));
                    return;
                }
                completion.complete(new ScreenshotPixels(out.toByteArray(), bitmap.getWidth(),
                        bitmap.getHeight(), screenshot.getTimestamp(), ""));
            } catch (Exception e) {
                completion.complete(ScreenshotPixels.failure(e.getClass().getSimpleName()));
            } finally {
                try { if (bitmap != null) bitmap.recycle(); } catch (RuntimeException ignored) { }
                try { if (hardwareBitmap != null) hardwareBitmap.recycle(); } catch (RuntimeException ignored) { }
                try { if (buffer != null) buffer.close(); } catch (RuntimeException ignored) { }
                onCaptured.run();
            }
        }

        @Override
        public void onFailure(int errorCode) {
            acquired.accept(System.nanoTime());
            onCaptured.run();
            completion.complete(ScreenshotPixels.failure("take_screenshot_failed_" + errorCode));
        }
    }
}
