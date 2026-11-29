module com.roseroots.kitchen {
    requires javafx.controls;
    requires java.net.http;
    requires java.desktop;
    requires java.prefs;
    requires com.google.gson;
    exports com.roseroots.kitchen.app to javafx.graphics;
}
