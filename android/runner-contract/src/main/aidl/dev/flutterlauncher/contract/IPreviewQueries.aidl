package dev.flutterlauncher.contract;
import android.os.Bundle;
import dev.flutterlauncher.contract.CatalogPayload;
import dev.flutterlauncher.contract.CalendarFilter;
import dev.flutterlauncher.contract.ICalendarNotice;
import dev.flutterlauncher.contract.IRendererTool;
import dev.flutterlauncher.contract.IPreviewSensors;
import android.view.Surface;

/** Issued by Home for one live preview. Neither project nor data source is supplied by the runner. */
interface IPreviewQueries {
    Bundle searchContacts(int protocol, String query, in String[] fields, long limit);
    const int MODEL_LIST = 1;
    const int AGENT_START = 2;
    const int AGENT_SEND = 3;
    const int AGENT_EVENTS = 4;
    const int AGENT_CANCEL = 5;
    const int AGENT_HISTORY = 6;
    const int AGENT_OPEN_PANEL = 7;
    const int MODEL_CAPABILITIES = 8;
    const int MODEL_GENERATE = 9;
    const int MODEL_STREAM = 10;
    const int MODEL_EVENTS = 11;
    const int MODEL_CANCEL = 12;
    Bundle agent(int protocol, int operation, String arguments);
    Bundle calendars(int protocol);
    Bundle calendarEvents(int protocol, in CalendarFilter filter);
    void watchCalendar(int protocol, ICalendarNotice notice);
    void stopCalendar(int protocol, ICalendarNotice notice);
    Bundle personalAction(int protocol, String method, @nullable String argument);
    Bundle bindTool(int protocol, boolean register, String descriptor, IRendererTool peer);
    Bundle dartCommand(int protocol, String operation, String arguments);
    CatalogPayload catalog(int protocol, int query, String arguments);
    void observeApps(int protocol, String operation, boolean listen, ICalendarNotice notice);
    Bundle storage(int protocol, String operation, String arguments);
    void observeStorage(int protocol, String operation, boolean listen, ICalendarNotice notice);
    IPreviewSensors connectSensors(int protocol, IBinder owner);
    CatalogPayload storagePayload(int protocol, String operation, in CatalogPayload arguments);
    Bundle subscriptionMetrics(int protocol);
    oneway void pauseHaptics(int protocol);
    Bundle hapticAction(int protocol, String operation, String arguments);
    Bundle appAction(int protocol, String operation, String arguments);
    Bundle widget(int protocol, String operation, String arguments);
    Bundle mountWidget(int protocol, String handle, int width, int height, in Surface surface);
    void releaseWidgetSurface(int protocol, String mount);
    oneway void widgetTouch(int protocol, String mount, int action, float x, float y);
}
