// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.muntashirakon.AppManager.servermanager;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import io.github.muntashirakon.AppManager.logs.Log;
import io.github.muntashirakon.AppManager.utils.ContextUtils;
import moe.shizuku.server.IRemoteProcess;
import moe.shizuku.server.IShizukuService;
import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuBinderWrapper;

/**
 * Starts the local server ({@code run_server}) as the shell user using Shizuku.
 * <p>
 * The executed command is exactly the one returned by
 * {@link ServerConfig#getServerRunnerCommand()} — the same command that is displayed in the
 * mode of operation screen and that users would otherwise have to run manually using
 * {@code rish} or an ADB shell (see {@link LocalServerManager#useAdbStartServer()}). Port and
 * token are therefore taken from the project's own configuration instead of any parallel
 * mechanism.
 * <p>
 * The native launcher ({@code run_server.c}) forks a detached server process and redirects that
 * process' standard streams to {@code /dev/null} before executing {@code app_process}. As a
 * consequence the server's own {@code "Success! Server has started."} message can never be
 * observed through the process pipe. A successful start is therefore detected as:
 * <ol>
 *     <li>the launcher process exits with code {@code 0} (all of its error paths return {@code 1}
 *     and print an {@code Error! ...} line to stderr), and</li>
 *     <li>the local server becomes reachable on the configured local port
 *     ({@link LocalServer#checkServerHealth(Context)}).</li>
 * </ol>
 * Before starting, a listener on the configured port that cannot be authenticated is treated as a
 * stale {@code am_local_server} (for example one left behind by a previous installation, whose
 * token no longer matches the current app data). Such a listener would make the new server fail
 * to bind while being invisible through the pipe, so it is stopped with the same
 * {@code killall am_local_server} command used by {@link LocalServerManager#stopServer()}, and the
 * start is retried. The server itself writes its errors to {@code /data/local/tmp/am.txt}.
 * <p>
 * The process is started through the public binder API ({@code IShizukuService.newProcess()})
 * because {@link Shizuku}'s own process helper is not part of the public API since 13.1.
 */
public final class ShizukuServerStarter {
    private static final String TAG = ShizukuServerStarter.class.getSimpleName();

    /** Prefix used by the native launcher for failures; such lines are printed to stderr. */
    static final String ERROR_MARKER = "Error!";

    /** Upper bound for the launcher to copy the jars and fork the detached server. */
    static final long LAUNCHER_EXIT_TIMEOUT_SECONDS = 60;
    /** Upper bound for the detached server to start accepting connections. */
    static final long SERVER_HEALTH_TIMEOUT_SECONDS = 20;
    static final long SERVER_HEALTH_CHECK_INTERVAL_MILLIS = 500;
    /** Number of most recent launcher output lines kept for error reporting. */
    static final int MAX_CAPTURED_LINES = 20;
    /** Upper bound for the {@code killall} process that stops a stale local server. */
    private static final long STALE_SERVER_STOP_TIMEOUT_SECONDS = 5;
    /** Time given to the kernel/old process to release the port after it was killed. */
    private static final long STALE_SERVER_STOP_SETTLE_MILLIS = 1000;
    /** File where the server process itself writes its errors (see {@code FLog}). */
    static final String SERVER_LOG_PATH = "/data/local/tmp/am.txt";

    private ShizukuServerStarter() {
    }

    /**
     * Whether Shizuku is currently running (binder alive) and the user has granted the
     * permission to use it.
     */
    public static boolean isShizukuAuthorized() {
        try {
            // pingBinder() returns false when the Shizuku app is not installed or not started;
            // checkSelfPermission() throws a RuntimeException when the service is unreachable.
            return Shizuku.pingBinder()
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Starts the local server via Shizuku and waits until it accepts connections on the
     * configured local port.
     *
     * @throws IOException when the launcher failed (non-zero exit code, timeout), when the
     *                     process streams could not be read, or when the server did not become
     *                     healthy within {@link #SERVER_HEALTH_TIMEOUT_SECONDS}; the message
     *                     contains the captured launcher output
     */
    public static void startServerViaShizuku() throws IOException {
        IBinder binder = Shizuku.getBinder();
        if (binder == null || !binder.pingBinder()) {
            throw new IOException("Shizuku binder is not available.");
        }
        final IShizukuService service;
        try {
            service = IShizukuService.Stub.asInterface(new ShizukuBinderWrapper(binder));
        } catch (RuntimeException e) {
            throw new IOException("Could not access the Shizuku service.", e);
        }
        Context context = ContextUtils.getDeContext(ContextUtils.getContext());
        int port = ServerConfig.getLocalServerPort();
        long startTime = SystemClock.elapsedRealtime();
        try {
            if (LocalServer.checkServerHealth(context)) {
                Log.d(TAG, "Local server is already healthy on port %d; nothing to start", port);
                return;
            }
        } catch (RuntimeException e) {
            Log.d(TAG, "Health check before start failed: %s", e.toString());
        }
        if (isPortOccupied(context)) {
            // The port is held by a listener that does not accept our token, e.g. a stale
            // am_local_server left behind by a previous installation (app data cleared -> the
            // token changed). The launcher would only fail to bind such a port, so stop the
            // stale server first, exactly like LocalServerManager.stopServer() does.
            Log.d(TAG, "Port %d is occupied by a server that cannot be authenticated; stopping it", port);
            stopStaleServer(service);
            SystemClock.sleep(STALE_SERVER_STOP_SETTLE_MILLIS);
        }
        String command = ServerConfig.getServerRunnerCommand();
        Log.d(TAG, "Starting local server via Shizuku: %s", command);
        OutputCapture output = launch(service, command);
        if (awaitHealthy(context)) {
            Log.d(TAG, "Local server is healthy on port %d after %d ms", port,
                    SystemClock.elapsedRealtime() - startTime);
            return;
        }
        String reason = buildFailureReason("Local server did not become healthy on port " + port
                + " within " + SERVER_HEALTH_TIMEOUT_SECONDS + " seconds",
                SystemClock.elapsedRealtime() - startTime, output);
        String hint = "The server writes its own errors to " + SERVER_LOG_PATH + ".";
        Log.e(TAG, "%s%n%s%n%s", reason, hint, output.describe());
        throw new IOException(reason + "\n" + hint + "\n" + output.describe());
    }

    /**
     * Launches the native server launcher and waits for it to exit, verifying its exit code.
     *
     * @return the captured launcher output
     */
    @NonNull
    private static OutputCapture launch(@NonNull IShizukuService service, @NonNull String command)
            throws IOException {
        long launchStart = SystemClock.elapsedRealtime();
        final IRemoteProcess remoteProcess;
        try {
            remoteProcess = service.newProcess(command.split(" "), null, null);
        } catch (RemoteException | RuntimeException e) {
            throw new IOException("Could not start the local server via Shizuku.", e);
        }
        OutputCapture output = new OutputCapture();
        try {
            output.start(remoteProcess);
        } catch (RemoteException | RuntimeException e) {
            destroyQuietly(remoteProcess);
            throw new IOException("Could not open the launcher output streams.", e);
        }
        boolean exited;
        try {
            exited = remoteProcess.waitForTimeout(LAUNCHER_EXIT_TIMEOUT_SECONDS,
                    TimeUnit.SECONDS.toString());
        } catch (RemoteException | RuntimeException e) {
            destroyQuietly(remoteProcess);
            throw new IOException("Could not wait for the launcher process.", e);
        }
        // The launcher prints its diagnostics before exiting; give the readers a moment to
        // drain the pipes so that error messages are complete.
        output.awaitCompletion(2_000);
        long elapsed = SystemClock.elapsedRealtime() - launchStart;
        if (!exited) {
            destroyQuietly(remoteProcess);
            String reason = buildFailureReason("Launcher did not exit within "
                    + LAUNCHER_EXIT_TIMEOUT_SECONDS + " seconds", elapsed, output);
            Log.e(TAG, "%s%n%s", reason, output.describe());
            throw new IOException(reason + "\n" + output.describe());
        }
        int exitCode;
        try {
            exitCode = remoteProcess.exitValue();
        } catch (RemoteException | RuntimeException e) {
            throw new IOException("Could not read the launcher exit code.", e);
        }
        if (exitCode != 0) {
            String reason = buildFailureReason("Launcher exited with code " + exitCode, elapsed, output);
            Log.e(TAG, "%s%n%s", reason, output.describe());
            throw new IOException(reason + "\n" + output.describe());
        }
        Log.d(TAG, "Launcher exited with code 0 after %d ms", elapsed);
        return output;
    }

    private static boolean awaitHealthy(@NonNull Context context) {
        long deadline = SystemClock.elapsedRealtime()
                + TimeUnit.SECONDS.toMillis(SERVER_HEALTH_TIMEOUT_SECONDS);
        while (SystemClock.elapsedRealtime() < deadline) {
            try {
                if (LocalServer.checkServerHealth(context)) {
                    return true;
                }
            } catch (RuntimeException ignored) {
                // Keep polling: the server may still be starting.
            }
            SystemClock.sleep(SERVER_HEALTH_CHECK_INTERVAL_MILLIS);
        }
        return false;
    }

    /**
     * Whether something is already listening on the configured local port. A free port can be
     * bound, an occupied one cannot.
     */
    private static boolean isPortOccupied(@NonNull Context context) {
        return !LocalServer.isLocalPortAvailable(context);
    }

    /**
     * Stops a stale {@code am_local_server} process with the same command that
     * {@link LocalServerManager#stopServer()} uses over an ADB shell.
     */
    private static void stopStaleServer(@NonNull IShizukuService service) throws IOException {
        final IRemoteProcess killProcess;
        try {
            killProcess = service.newProcess(
                    new String[]{"/system/bin/sh", "-c", "killall am_local_server"},
                    null, null);
        } catch (RemoteException | RuntimeException e) {
            throw new IOException("Could not stop the stale local server.", e);
        }
        try {
            if (killProcess.waitForTimeout(STALE_SERVER_STOP_TIMEOUT_SECONDS,
                    TimeUnit.SECONDS.toString())) {
                try {
                    Log.d(TAG, "killall am_local_server exited with code %d",
                            killProcess.exitValue());
                } catch (RemoteException | RuntimeException e) {
                    Log.d(TAG, "Could not read the killall exit code: %s", e.toString());
                }
            } else {
                Log.d(TAG, "killall am_local_server did not exit within %d seconds",
                        STALE_SERVER_STOP_TIMEOUT_SECONDS);
            }
        } catch (RemoteException | RuntimeException e) {
            Log.d(TAG, "Could not wait for killall to finish: %s", e.toString());
        } finally {
            destroyQuietly(killProcess);
        }
        Log.d(TAG, "Stale local server stopped");
    }

    @NonNull
    private static String buildFailureReason(@NonNull String reason, long elapsedMs,
                                             @NonNull OutputCapture output) {
        String firstError = output.firstError();
        StringBuilder builder = new StringBuilder(reason)
                .append(" (after ").append(elapsedMs).append(" ms)");
        if (firstError != null) {
            builder.append(": ").append(firstError);
        }
        return builder.toString();
    }

    private static void destroyQuietly(@NonNull IRemoteProcess remoteProcess) {
        try {
            remoteProcess.destroy();
        } catch (RemoteException | RuntimeException ignored) {
        }
    }

    /**
     * Reads one process stream until EOF, logging every line and keeping the most recent ones
     * for error reporting.
     */
    static void pump(@NonNull InputStream inputStream, @NonNull String streamName,
                     @NonNull OutputCapture capture) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream))) {
            String line;
            while ((line = reader.readLine()) != null) {
                capture.add(streamName, line);
            }
        } catch (IOException e) {
            capture.add(streamName, "<stream error: "
                    + (e.getMessage() != null ? e.getMessage() : e.toString()) + ">");
        }
    }

    /**
     * Captures the launcher output from both the standard output and the standard error
     * streams. The native launcher writes failures ({@code "Error! ..."}) to stderr, so both
     * streams must be read.
     */
    static final class OutputCapture {
        private final List<String> mRecent = new ArrayList<>();
        @Nullable
        private volatile String mFirstError;
        @Nullable
        private Thread mStdoutReader;
        @Nullable
        private Thread mStderrReader;

        synchronized void add(@NonNull String streamName, @NonNull String line) {
            Log.d(TAG, "[%s] %s", streamName, line);
            if (mFirstError == null && line.startsWith(ERROR_MARKER)) {
                mFirstError = line;
            }
            mRecent.add(streamName + ": " + line);
            while (mRecent.size() > MAX_CAPTURED_LINES) {
                mRecent.remove(0);
            }
        }

        @Nullable
        synchronized String firstError() {
            return mFirstError;
        }

        @NonNull
        synchronized String describe() {
            if (mRecent.isEmpty()) {
                return "No launcher output was captured.";
            }
            StringBuilder builder = new StringBuilder("Launcher output:");
            for (String line : mRecent) {
                builder.append('\n').append(line);
            }
            return builder.toString();
        }

        void start(@NonNull IRemoteProcess process) throws RemoteException {
            InputStream stdout = new ParcelFileDescriptor.AutoCloseInputStream(process.getInputStream());
            InputStream stderr = new ParcelFileDescriptor.AutoCloseInputStream(process.getErrorStream());
            Thread stdoutReader = newReader("stdout", stdout);
            Thread stderrReader = newReader("stderr", stderr);
            mStdoutReader = stdoutReader;
            mStderrReader = stderrReader;
            stdoutReader.start();
            stderrReader.start();
        }

        @NonNull
        private Thread newReader(@NonNull String streamName, @NonNull InputStream inputStream) {
            Thread thread = new Thread(() -> pump(inputStream, streamName, OutputCapture.this),
                    TAG + '-' + streamName);
            thread.setDaemon(true);
            return thread;
        }

        void awaitCompletion(long timeoutMillis) {
            long deadline = SystemClock.elapsedRealtime() + timeoutMillis;
            for (Thread reader : new Thread[]{mStdoutReader, mStderrReader}) {
                if (reader == null) {
                    continue;
                }
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0) {
                    return;
                }
                try {
                    reader.join(remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }
}
