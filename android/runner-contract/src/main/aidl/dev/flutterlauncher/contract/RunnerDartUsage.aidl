package dev.flutterlauncher.contract;

parcelable RunnerDartUsage {
    String run;
    String mode;
    String entry;
    int[] pids;
    long pssKb;
    boolean partial;
    long diskBytes;
}
