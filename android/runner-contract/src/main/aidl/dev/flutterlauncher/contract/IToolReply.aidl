package dev.flutterlauncher.contract;

/** One completion for one invocation. Only JSON crosses the UID boundary. */
oneway interface IToolReply {
    void finish(@nullable String json);
}
