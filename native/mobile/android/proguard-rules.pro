# A5 JNI keep rules for libdalapp_mobile.so when release minification is enabled.
-keepclassmembers class com.henry.dalapp.mobile.VpsVault {
    byte[] memberKey();
    byte[] modelSlot(byte[]);
    java.io.InputStream open(java.lang.String);
    boolean cancelled();
}
-keep class com.henry.dalapp.mobile.NativeBinding {
    native <methods>;
}
-keep class com.henry.dalapp.mobile.NativeBinding$Failure {
    public <init>(java.lang.String);
}
-keep class com.henry.dalapp.mobile.ModelBinding {
    private byte[] home;
    private byte[] service;
    private long revision;
    private byte[] protocol;
    private com.henry.dalapp.mobile.ModelBinding$Call begin(byte[], byte[], byte[]);
}
-keep class com.henry.dalapp.mobile.ModelBinding$Call {
    private boolean ready(long);
    private void release();
    public java.lang.Object get();
}
-keep interface com.henry.dalapp.mobile.ServiceConnections {
    byte[] load(byte[]);
}
-keep interface com.henry.dalapp.mobile.ServiceConnections$Writer {
    void save(byte[], byte[]);
}
-keep interface com.henry.dalapp.mobile.ServiceConnections$Editable {
    void forgetBoth(java.lang.String);
}
-keep interface com.henry.dalapp.mobile.HttpChannel {
    boolean supports(byte[]);
    com.henry.dalapp.mobile.HttpChannel$Request prepare(byte[], byte[], byte[], byte[], byte[]);
    com.henry.dalapp.mobile.HttpChannel$Stream open(byte[], byte[], byte[], byte[], byte[]);
}
-keep interface com.henry.dalapp.mobile.HttpChannel$Request { *; }
-keep interface com.henry.dalapp.mobile.HttpChannel$Stream {
    int status();
    byte[] read(int);
    void cancel();
    void close();
}
-keep class com.henry.dalapp.mobile.HttpChannel$NotSentException {
    *;
}
