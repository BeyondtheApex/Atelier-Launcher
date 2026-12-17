package dev.flutterlauncher.contract;

parcelable CalendarFilter {
    long[] calendars;
    long start;
    long end;
    boolean allDayRange;
    long allDayStart;
    long allDayEnd;
    String[] fields;
    long limit;
}
