package com.contourscan.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class PcRouting {
    private static final Pattern RTX = Pattern.compile("RTX\\s+([2-5])([0-9])\\d{2}", Pattern.CASE_INSENSITIVE);

    static Network network(Context context, boolean wifiOnly, Network scheduled) {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        if (manager == null) return null;
        Network active = manager.getActiveNetwork();
        if (!wifiOnly) return active == null ? scheduled : active;
        if (isWifi(manager, active)) return active;
        NetworkCapabilities activeCaps = active == null ? null : manager.getNetworkCapabilities(active);
        if (activeCaps != null && activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null;
        if (isWifi(manager, scheduled)) return scheduled;
        for (Network option : manager.getAllNetworks()) {
            if (isWifi(manager, option)) return option;
        }
        return null;
    }

    private static boolean isWifi(ConnectivityManager manager, Network network) {
        if (network == null) return false;
        NetworkCapabilities caps = manager.getNetworkCapabilities(network);
        return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR);
    }

    static Map<String, PcClient.Status> scan(List<PcClient.Pc> pcs, Network network) {
        Map<String, PcClient.Status> found = new HashMap<>();
        for (PcClient.Pc pc : pcs) {
            try {
                found.put(pc.id(), PcClient.status(pc, network));
            } catch (java.io.IOException ignored) {
                // A PC that isn't reachable remains selectable for a later upload.
            }
        }
        return found;
    }

    static PcClient.Status best(Map<String, PcClient.Status> live, String quality, boolean split) {
        PcClient.Status best = null;
        for (PcClient.Status candidate : live.values()) {
            if (!candidate.ready() || !candidate.supports(quality) || split && !splitAvailable(candidate, live)) continue;
            if (best == null || compare(candidate, best, quality) < 0) best = candidate;
        }
        return best;
    }

    static boolean splitAvailable(PcClient.Status main, Map<String, PcClient.Status> live) {
        if (main == null || !main.ready()) return false;
        PcClient.Status partner = live.get(main.partner());
        return partner != null && partner.ready() && main.load() == 0 && partner.load() == 0;
    }

    static boolean splitRecommended(int photos, PcClient.Status main, Map<String, PcClient.Status> live) {
        return photos >= 80 && splitAvailable(main, live) && main.vram() >= 4096
                && live.get(main.partner()).vram() >= 4096;
    }

    private static int compare(PcClient.Status a, PcClient.Status b, String quality) {
        double timeA = a.seconds(quality);
        double timeB = b.seconds(quality);
        if (timeA > 0 && timeB > 0) {
            int time = Double.compare(timeA * (a.load() + 1), timeB * (b.load() + 1));
            if (time != 0) return time;
        } else {
            int load = Integer.compare(a.load(), b.load());
            if (load != 0) return load;
            int gpu = Integer.compare(rank(b), rank(a));
            if (gpu != 0) return gpu;
        }
        return a.name().compareToIgnoreCase(b.name());
    }

    private static int rank(PcClient.Status pc) {
        Matcher rtx = RTX.matcher(pc.gpu());
        int model = rtx.find() ? (rtx.group(1).charAt(0) - '0') * 5 + (rtx.group(2).charAt(0) - '0') * 9 : 0;
        return model + Math.min(24, pc.vram() / 1024) + Math.min(12, pc.cores() / 4);
    }
}
