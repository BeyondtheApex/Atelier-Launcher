package dev.flutterlauncher.contract;

parcelable WorkspaceUsage {
    String project;
    String folder;
    long logical;
    long allocated;
    long entries;
    long lastWrite;
}
