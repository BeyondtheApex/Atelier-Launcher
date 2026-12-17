package dev.flutterlauncher.home

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import androidx.activity.ComponentDialog
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.util.function.Consumer

internal object HostDialogs {
    private fun show(activity: Activity, cancel: Runnable?, content: @Composable (ComponentDialog) -> Unit): ComponentDialog {
        val dialog = ComponentDialog(activity)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.setContentView(ComposeView(dialog.context).apply {
            setContent { WorkspaceTheme { Surface(shape = MaterialTheme.shapes.large, modifier = Modifier.widthIn(max = 480.dp)) {
                Column(Modifier.fillMaxWidth().padding(20.dp)) { content(dialog) }
            } } }
        })
        dialog.setOnCancelListener { cancel?.run() }
        if (activity.findViewById<WorkspaceWindow>(R.id.studio_workspace_window) != null) dialog.window?.managementBackdrop()
        dialog.show()
        return dialog
    }

    @JvmStatic fun message(activity: Activity, title: Int, message: String, positive: Int, accept: Runnable?,
                           negative: Int, decline: Runnable?): ComponentDialog = show(activity,null) { dialog ->
        Text(stringResource(title),style=MaterialTheme.typography.titleLarge)
        Text(message,Modifier.heightIn(max=360.dp).verticalScroll(rememberScrollState()).padding(vertical=14.dp))
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End) {
            if(negative!=0) TextButton(onClick={dialog.dismiss();decline?.run()}){Text(stringResource(negative))}
            Button(onClick={dialog.dismiss();accept?.run()}){Text(stringResource(positive))}
        }
    }

    @JvmStatic fun choose(activity: Activity, title: Int, labels: List<String>, multiple: Boolean, positive: Int,
                          cancel: Runnable?, accept: Consumer<List<Int>>): ComponentDialog = show(activity,cancel) { dialog ->
        val selected=remember { mutableStateListOf<Int>() }
        Text(stringResource(title),style=MaterialTheme.typography.titleLarge)
        LazyColumn(Modifier.fillMaxWidth().heightIn(max=360.dp)) {
            itemsIndexed(labels){i,label->
                Row(Modifier.fillMaxWidth().clickable {
                    if(multiple) {if(!selected.remove(i))selected.add(i)}
                    else {dialog.dismiss();accept.accept(listOf(i))}
                }.padding(horizontal=12.dp, vertical=9.dp),verticalAlignment=Alignment.CenterVertically){
                    if(multiple)Checkbox(i in selected,null,Modifier.padding(end=8.dp))
                    Text(label)
                }
            }
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End) {
            TextButton(onClick={dialog.cancel()}){Text(stringResource(R.string.ui_cancel))}
            if(multiple)Button(onClick={dialog.dismiss();accept.accept(selected.sorted())}){Text(stringResource(positive))}
        }
    }
}
