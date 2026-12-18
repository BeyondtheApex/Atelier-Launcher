package dev.flutterlauncher.contract;
import android.os.ParcelFileDescriptor;

/** Issued only to the verified host. A handle controls exactly one child. */
interface IDartRun {
    String read(int cursor, boolean awaitCompilation);
    void input(String text, boolean eof);
    void cancel();
    boolean finished();
    ParcelFileDescriptor capture();
    ParcelFileDescriptor frame(String request);
    String reload(@nullable String source);
}
