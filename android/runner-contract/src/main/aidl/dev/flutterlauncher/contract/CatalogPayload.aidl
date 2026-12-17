package dev.flutterlauncher.contract;
import android.os.ParcelFileDescriptor;

/** Encoded Flutter result. Large icon atlases use one read-only descriptor for the complete batch. */
parcelable CatalogPayload {
    int size;
    @nullable byte[] inlineBytes;
    @nullable ParcelFileDescriptor file;
    /** Read-only PNG created by Home for this authorized preview.capture reply. */
    @nullable ParcelFileDescriptor capture;
}
