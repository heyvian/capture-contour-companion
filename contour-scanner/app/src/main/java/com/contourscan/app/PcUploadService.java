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
import android.os.PersistableBundle;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class PcUploadService extends JobService {
    private final ExecutorService work = Executors.newFixedThreadPool(2);
    private final Map<Integer, PcClient.Cancel> operations = new HashMap<>();

    static boolean schedule(Context context, RemoteStore.Transfer transfer) {
        PersistableBundle info = new PersistableBundle();
        info.putString("upload", transfer.id());
        JobInfo.Builder job = new JobInfo.Builder(transfer.schedule(), new ComponentName(context, PcUploadService.class))
                .setExtras(info).setPersisted(true)
                .setBackoffCriteria(20_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL);
        if (transfer.wifi() && Build.VERSION.SDK_INT >= 28) {
            job.setRequiredNetwork(new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build());
        } else {
            job.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY);
        }
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        try {
            return scheduler != null && scheduler.schedule(job.build()) == JobScheduler.RESULT_SUCCESS;
        } catch (IllegalArgumentException | IllegalStateException error) {
            return false;
        }
    }

    static void cancel(Context context, RemoteStore.Transfer transfer) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler != null) scheduler.cancel(transfer.schedule());
    }

    @Override public boolean onStartJob(JobParameters parameters) {
        PcClient.Cancel cancel = new PcClient.Cancel();
        operations.put(parameters.getJobId(), cancel);
        work.execute(() -> {
            boolean retry = send(parameters, cancel);
            new android.os.Handler(getMainLooper()).post(() -> {
                if (operations.remove(parameters.getJobId(), cancel)) jobFinished(parameters, retry);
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
        work.shutdownNow();
        super.onDestroy();
    }

    private boolean send(JobParameters parameters, PcClient.Cancel cancel) {
        RemoteStore store = new RemoteStore(this);
        String id = parameters.getExtras().getString("upload");
        RemoteStore.Transfer transfer = store.transfer(id);
        if (transfer == null || transfer.state().equals("sent") || transfer.state().equals("error")) return false;
        Network scheduled = Build.VERSION.SDK_INT >= 28 ? parameters.getNetwork() : null;
        Network network = PcRouting.network(this, transfer.wifi(), scheduled);
        if (network == null) {
            note(store, transfer.update(transfer.target(), "waiting",
                    transfer.wifi() ? "Waiting for Wi-Fi" : "Waiting for a network"), cancel);
            return true;
        }
        List<PcClient.Pc> pcs = store.pcs();
        try {
            String target = transfer.target();
            if (target.isEmpty()) {
                var live = PcRouting.scan(pcs, network);
                var best = PcRouting.best(live, transfer.quality(), transfer.split());
                if (best == null && transfer.split()) best = PcRouting.best(live, transfer.quality(), false);
                if (best == null) {
                    note(store, transfer.update("", "waiting", "Waiting for a paired PC with COLMAP"), cancel);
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
            transfer = transfer.update(target, "sending", "Sending photos to " + pc.name());
            store.save(transfer);
            PcClient.upload(pc, network, store.archive(transfer.id()), transfer, cancel);
            cancel.check();
            store.save(transfer.update(target, "sent", "Sent to " + pc.name()));
            store.archive(transfer.id()).delete();
            return false;
        } catch (PcClient.ResponseError error) {
            note(store, transfer.update(transfer.target(), error.permanent() ? "error" : "waiting", error.getMessage()), cancel);
            return !error.permanent();
        } catch (IOException error) {
            note(store, transfer.update(transfer.target(), "waiting",
                    "Transfer interrupted. Contour will retry on the selected network."), cancel);
            return true;
        }
    }

    private void note(RemoteStore store, RemoteStore.Transfer transfer, PcClient.Cancel cancel) {
        try {
            cancel.check();
            if (store.transfer(transfer.id()) != null) store.save(transfer);
        } catch (IOException ignored) {
        }
    }

    private static PcClient.Pc find(List<PcClient.Pc> pcs, String id) {
        for (var pc : pcs) if (pc.id().equals(id)) return pc;
        return null;
    }
}
