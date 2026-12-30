package io.github.h1ddenadm1n.hideicon;

import android.app.Application;

import java.util.concurrent.CopyOnWriteArrayList;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

/**
 * Application entry. Connects to the LSPosed framework service (libxposed service API)
 * so the config activity can read/write remote preferences.
 */
public class App extends Application implements XposedServiceHelper.OnServiceListener {

    public interface ServiceListener {
        void onServiceChanged(XposedService service);
    }

    private static volatile XposedService sService;
    private static final CopyOnWriteArrayList<ServiceListener> sListeners = new CopyOnWriteArrayList<>();

    @Override
    public void onCreate() {
        super.onCreate();
        XposedServiceHelper.registerListener(this);
    }

    @Override
    public void onServiceBind(XposedService service) {
        sService = service;
        for (ServiceListener l : sListeners) {
            l.onServiceChanged(service);
        }
    }

    @Override
    public void onServiceDied(XposedService service) {
        if (sService == service) {
            sService = null;
        }
        for (ServiceListener l : sListeners) {
            l.onServiceChanged(null);
        }
    }

    public static XposedService getService() {
        return sService;
    }

    public static void addListener(ServiceListener l) {
        sListeners.addIfAbsent(l);
    }

    public static void removeListener(ServiceListener l) {
        sListeners.remove(l);
    }
}
