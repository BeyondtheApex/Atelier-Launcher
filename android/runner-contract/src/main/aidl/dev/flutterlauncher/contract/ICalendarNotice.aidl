package dev.flutterlauncher.contract;

oneway interface ICalendarNotice {
    void changed();
    void failed(String error);
    void ended();
}
