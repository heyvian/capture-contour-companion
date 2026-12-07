package com.contourscan.app;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.UUID;

final class PhotoDraft {
    private final File directory;

    private PhotoDraft(File directory) {
        this.directory = directory;
    }

    static PhotoDraft create(Context context) throws IOException {
        File directory = new File(root(context), UUID.randomUUID().toString());
        if (!directory.mkdirs()) throw new IOException("Could not create the camera photo folder.");
        return new PhotoDraft(directory);
    }

    static PhotoDraft find(Context context, String id) {
        if (id == null || !id.matches("[a-f0-9-]{36}")) return null;
        File directory = new File(root(context), id);
        return directory.isDirectory() ? new PhotoDraft(directory) : null;
    }

    static List<PhotoDraft> list(Context context) {
        File[] directories = root(context).listFiles(File::isDirectory);
        if (directories == null) return Collections.emptyList();
        List<PhotoDraft> drafts = new ArrayList<>();
        for (File directory : directories) {
            PhotoDraft draft = new PhotoDraft(directory);
            if (!draft.photos().isEmpty()) drafts.add(draft);
        }
        drafts.sort(Comparator.comparingLong(PhotoDraft::updated).reversed());
        return drafts;
    }

    private static File root(Context context) {
        return new File(context.getNoBackupFilesDir(), "camera-scans");
    }

    List<File> photos() {
        File[] files = directory.listFiles((dir, name) -> name.matches("[0-9]{4}\\.jpg"));
        if (files == null) return Collections.emptyList();
        Arrays.sort(files);
        return Arrays.asList(files);
    }

    long updated() { return directory.lastModified(); }
    File directory() { return directory; }
    String id() { return directory.getName(); }

    void discard() {
        File[] files = directory.listFiles();
        if (files != null) for (File file : files) file.delete();
        directory.delete();
    }
}
