package dev.flutterlauncher.contract;

import android.os.Bundle;
import dev.flutterlauncher.contract.ISensorNotice;

interface IPreviewSensors {
    Bundle request(String operation, String arguments);
    Bundle listen(String handle, boolean enabled, ISensorNotice listener);
    oneway void acknowledge(String handle, ISensorNotice listener);
    oneway void resumed(boolean value);
}
