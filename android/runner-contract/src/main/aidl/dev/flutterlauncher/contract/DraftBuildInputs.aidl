package dev.flutterlauncher.contract;

import android.os.ParcelFileDescriptor;

parcelable DraftBuildInputs {
    String entry;
    int dataFormat;
    byte[] revision;
    String packageRevision;
    @nullable ParcelFileDescriptor declarations;
    @nullable ParcelFileDescriptor archive;
}
