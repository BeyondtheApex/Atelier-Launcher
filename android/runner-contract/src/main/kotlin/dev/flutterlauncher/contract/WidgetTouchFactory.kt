package dev.flutterlauncher.contract

import android.content.Context
import android.graphics.Matrix
import android.view.MotionEvent
import android.view.View
import io.flutter.embedding.android.AndroidTouchProcessor
import io.flutter.embedding.engine.renderer.FlutterRenderer
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.platform.PlatformView
import io.flutter.plugin.platform.PlatformViewFactory
import io.flutter.plugin.platform.PlatformViewWrapper

/** Keep widget input in FlutterView coordinates while its texture moves. */
class WidgetTouchFactory(
    private val factory: PlatformViewFactory,
    private val renderer: FlutterRenderer,
    private val messenger: BinaryMessenger,
) : PlatformViewFactory(factory.createArgsCodec) {
    override fun create(context: Context, viewId: Int, args: Any?): PlatformView {
        val platform = factory.create(context, viewId, args)
        platform.view?.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                val wrapper = view.parent as? PlatformViewWrapper ?: return
                wrapper.setTouchProcessor(object : AndroidTouchProcessor(renderer, true) {
                    override fun onTouchEvent(event: MotionEvent, transformMatrix: Matrix): Boolean {
                        // Android dispatch subtracts the laid-out child position. Flutter's
                        // wrapper adds the previous move's margins, which can lag or lead
                        // layout during scrolling. Invert the actual dispatch translation.
                        // Keep the embedding's event tracking and gesture arbitration.
                        val parent = wrapper.parent as? View
                        if (parent != null) {
                            transformMatrix.setTranslate(
                                (wrapper.left - parent.scrollX).toFloat(),
                                (wrapper.top - parent.scrollY).toFloat(),
                            )
                        }
                        return super.onTouchEvent(event, transformMatrix)
                    }
                })
            }

            override fun onViewDetachedFromWindow(view: View) = Unit
        })
        val view = platform.view ?: return platform
        val bounds = WidgetBounds(view, messenger, viewId)
        return object : PlatformView by platform {
            override fun dispose() {
                bounds.dispose()
                platform.dispose()
            }
        }
    }
}
