package dev.flutterlauncher.contract;

parcelable RunnerProcess {
    int pid;
    int parent;
    String name;
    long pssKb;
    long rssKb;
    long privateKb;
}
