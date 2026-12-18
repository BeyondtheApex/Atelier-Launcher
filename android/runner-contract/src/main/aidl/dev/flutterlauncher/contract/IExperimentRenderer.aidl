package dev.flutterlauncher.contract;
import android.os.ParcelFileDescriptor;

// Private same-UID service bound by a single experiment.
interface IExperimentRenderer {
    int launch(String run, in String[] arguments, in ParcelFileDescriptor stdout, in ParcelFileDescriptor stderr);
    boolean ready();
    long pssKb();
    ParcelFileDescriptor capture();
    ParcelFileDescriptor frame(String request);
    String applyDelta();
    void shutdown();
}
