package com.contourscan.app;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class PcUploadService extends JobService {
    private static final int ROUTING_VERSION = 1;
    private static final ExecutorService work = Executors.newFixedThreadPool(2);
    private static final Map<String, PcClient.Cancel> sending = new ConcurrentHashMap<>();
    private final Map<Integer, PcClient.Cancel> operations = new HashMap<>();
    private final Handler main = new Handler(Looper.getMainLooper());

    static boolean schedule(Context context, RemoteStore.Transfer transfer) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler == null) return false;
        JobInfo current = scheduler.getPendingJob(transfer.schedule());
        if (current != null && current.getExtras().getInt("routing") == ROUTING_VERSION) return true;
        PersistableBundle info = new PersistableBundle();
        info.putString("upload", transfer.id());
        info.putInt("routing", ROUTING_VERSION);
        JobInfo.Builder job = new JobInfo.Builder(transfer.schedule(), new ComponentName(context, PcUploadService.class))
                .setExtras(info).setPersisted(true)
                .setBackoffCriteria(20_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL);
        if (transfer.wifi() && Build.VERSION.SDK_INT >= 28) {
            job.setRequiredNetwork(new NetworkRequest.Builder()
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build());
        } else {
            job.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY);
        }
        try {
            return scheduler.schedule(job.build()) == JobScheduler.RESULT_SUCCESS;
        } catch (IllegalArgumentException | IllegalStateException error) {
            return false;
        }
    }

    static void cancel(Context context, RemoteStore.Transfer transfer) {
        PcClient.Cancel cancel = sending.get(transfer.id());
        if (cancel != null) cancel.stop();
        cancelJob(context, transfer);
    }

    private static void cancelJob(Context context, RemoteStore.Transfer transfer) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler != null) scheduler.cancel(transfer.schedule());
    }

    static void sendNow(Context context, RemoteStore.Transfer transfer, Runnable changed) {
        Context app = context.getApplicationContext();
        PcClient.Cancel cancel = new PcClient.Cancel();
        if (sending.putIfAbsent(transfer.id(), cancel) != null) return;
        work.execute(() -> {
            try {
                if (!send(app, transfer.id(), null, cancel)) cancelJob(app, transfer);
            } finally {
                sending.remove(transfer.id(), cancel);
                changed.run();
            }
        });
    }

    static boolean isSending(RemoteStore.Transfer transfer) {
        return sending.containsKey(transfer.id());
    }

    @Override public boolean onStartJob(JobParameters parameters) {
        String id = parameters.getExtras().getString("upload");
        if (id == null) return false;
        PcClient.Cancel cancel = new PcClient.Cancel();
        operations.put(parameters.getJobId(), cancel);
        Network scheduled = Build.VERSION.SDK_INT >= 28 ? parameters.getNetwork() : null;
        work.execute(() -> {
            boolean retry = true;
            if (sending.putIfAbsent(id, cancel) == null) {
                try {
                    retry = send(this, id, scheduled, cancel);
                } finally {
                    sending.remove(id, cancel);
                }
            }
            boolean reschedule = retry;
            main.post(() -> {
                if (operations.remove(parameters.getJobId(), cancel)) jobFinished(parameters, reschedule);
            });
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters parameters) {
        PcClient.Cancel cancel = operations.remove(parameters.getJobId());
        if (cancel != null) cancel.stop();
        return true;
    }

    @Override public void onDestroy() {
        for (PcClient.Cancel cancel : operations.values()) cancel.stop();
        operations.clear();
        super.onDestroy();
    }

    private static boolean send(Context context, String id, Network scheduled, PcClient.Cancel cancel) {
        RemoteStore store = new RemoteStore(context);
        RemoteStore.Transfer transfer = store.transfer(id);
        if (transfer == null || !transfer.pending()) return false;
        Network network = PcRouting.network(context, transfer.wifi(), scheduled);
        if (network == null) {
            note(store, transfer.update(transfer.target(), "waiting",
                    transfer.wifi() ? "Waiting for a Wi-Fi route to your PC" : "Waiting for a network"), cancel);
            return true;
        }
        List<PcClient.Pc> pcs = store.pcs();
        try {
            cancel.check();
            if (!store.archive(id).isFile()) {
                note(store, transfer.update(transfer.target(), "error", "The queued photo package is missing."), cancel);
                return false;
            }
            String target = transfer.target();
            if (target.isEmpty()) {
                var live = PcRouting.scan(pcs, network);
                var best = PcRouting.best(live, transfer.quality(), transfer.split());
                if (best == null && transfer.split()) best = PcRouting.best(live, transfer.quality(), false);
                if (best == null) {
                    note(store, transfer.update("", "waiting", live.isEmpty()
                            ? "No paired PC reachable. Check Companion and Tailscale, then retry."
                            : ScanQuality.MAXIMUM.key.equals(transfer.quality())
                            ? "Waiting for an updated PC with COLMAP ready for Maximum detail."
                            : "A paired PC is online. Waiting for COLMAP to be ready."), cancel);
                    return true;
                }
                target = best.id();
            }
            var pc = find(pcs, target);
            if (pc == null) {
                note(store, transfer.update(target, "error", "Pair this PC again or submit the photos to another PC."), cancel);
                return false;
            }
            cancel.check();
            if (transfer.wifi()) {
                cancel.requireRoute(() -> network.equals(PcRouting.network(context, true, scheduled)));
            }
            if (ScanQuality.MAXIMUM.key.equals(transfer.quality())
                    && !PcClient.status(pc, network).supports(transfer.quality())) {
                note(store, transfer.update(target, "waiting", "Update " + pc.name() + " to use Maximum detail."), cancel);
                return true;
            }
            transfer = transfer.update(target, "sending", "Sending photos to " + pc.name());
            if (!store.updatePending(transfer)) return false;
            PcClient.Result result = PcClient.upload(pc, network, store.archive(transfer.id()), transfer, cancel);
            cancel.check();
            if (store.updatePending(transfer.update(target, "sent", "Sent to " + pc.name()))) {
                if (result.title().isEmpty() && !transfer.title().isEmpty()) {
                    var scan = new RemoteStore.Completed(pc, result.id(), result.photos(), result.created(),
                            result.title(), result.quality());
                    store.setScanTitle(scan.localId(), transfer.title());
                }
                store.archive(transfer.id()).delete();
            }
            return false;
        } catch (PcClient.ResponseError error) {
            note(store, transfer.update(transfer.target(), error.permanent() ? "error" : "waiting", error.getMessage()), cancel);
            return !error.permanent();
        } catch (IOException error) {
            String detail = transfer.wifi() && PcRouting.network(context, true, scheduled) == null
                    ? "Waiting for a Wi-Fi route to your PC" : "Could not finish sending to the PC. Contour will retry.";
            note(store, transfer.update(transfer.target(), "waiting",
                    detail), cancel);
            return true;
        }
    }

    private static void note(RemoteStore store, RemoteStore.Transfer transfer, PcClient.Cancel cancel) {
        if (cancel.stopped()) return;
        try {
            store.updatePending(transfer);
        } catch (IOException ignored) {
        }
    }

    private static PcClient.Pc find(List<PcClient.Pc> pcs, String id) {
        for (var pc : pcs) if (pc.id().equals(id)) return pc;
        return null;
    }
}
