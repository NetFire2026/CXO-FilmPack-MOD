package dev.cxo.filmpack.app

import android.widget.CheckBox
import dev.cxo.filmpack.app.models.ModelManagerDialog

class FaceParsingEvaluationTest : ForegroundEditorTest() {
    fun testEvaluationIsOptInAndPersistsAcrossDialogs() {
        val host = activity
        val prefs = host.getSharedPreferences("model_usage", 0)
        val original = prefs.all["segformer_eval"] as? Boolean
        val result = java.util.concurrent.FutureTask {
            try {
                prefs.edit().remove("segformer_eval").apply()
                var changes = 0
                for (enabled in listOf(false, true)) {
                    val dialog = ModelManagerDialog(host, onModelsChanged = { changes++ })
                    try {
                        dialog.show()
                        val toggle = dialog.window!!.decorView.findViewWithTag<CheckBox>("segformer_evaluation")
                        assertEquals(enabled, toggle.isChecked)
                        toggle.performClick()
                        assertEquals(!enabled, host.faceParsingEvaluation)
                    } finally {
                        dialog.dismiss()
                    }
                }
                assertEquals(2, changes)
            } finally {
                if (original == null) prefs.edit().remove("segformer_eval").apply()
                else host.faceParsingEvaluation = original
            }
        }
        instrumentation.runOnMainSync(result)
        result.get()
    }
}
