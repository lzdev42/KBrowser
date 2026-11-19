package xyz.kbrowser.jcef

internal interface KBCefDisposable : Disposable {
    fun isDisposed(): Boolean
}
