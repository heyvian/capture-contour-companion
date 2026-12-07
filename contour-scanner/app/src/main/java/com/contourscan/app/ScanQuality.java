package com.contourscan.app;

enum ScanQuality {
    BALANCED("medium", "Balanced"),
    HIGH("high", "High detail"),
    MAXIMUM("extreme", "Maximum detail");

    final String key;
    final String label;

    ScanQuality(String key, String label) {
        this.key = key;
        this.label = label;
    }

    static ScanQuality fromKey(String key) {
        for (ScanQuality quality : values()) {
            if (quality.key.equals(key)) return quality;
        }
        return null;
    }

    @Override public String toString() {
        return label;
    }
}
