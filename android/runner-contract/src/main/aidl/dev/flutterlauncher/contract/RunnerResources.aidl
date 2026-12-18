package dev.flutterlauncher.contract;

import dev.flutterlauncher.contract.RunnerProcess;
import dev.flutterlauncher.contract.RunnerDartUsage;

import dev.flutterlauncher.contract.WorkspaceUsage;

parcelable RunnerResources {
    RunnerProcess[] processes;
    long candidateDiskBytes;
    long sessionDiskBytes;
    long stagingDiskBytes;
    long historyDiskBytes;
    long sampledAtMillis;
    int processId;
    long processPssKb;
    long apkBytes;
    long workspaceDiskBytes;
    long compilerDiskBytes;
    RunnerDartUsage[] dartRuns;
    int dartActive;
    long dartDiskBytes;
    long dartPssKb;
    long cacheDiskBytes;
    long cleanableSourceBytes;
    long removedSourceBytes;
    WorkspaceUsage[] workspaceUsage;
}
