package com.arin.godmode

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.arin.data.Settings
import com.arin.llm.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A provider/model pair resolved from Arin's existing encrypted settings. */
data class GodmodeWorker(
    val id: String,
    val label: String,
    val provider: Provider,
    val key: String,
    val model: String,
    val endpoint: CustomApi.Endpoint? = null,
)

/** Independent G0DM0D3 manager orchestration. It never reads or delegates to Arin's Main Model selection. */
class GodmodeManager(private val settings: Settings) {
    fun availableWorkers(): List<GodmodeWorker> = buildList {
        // G0DM0D3 does not inherit the active Arin Main Model assignment.
        val chatSelection = settings.tabSelection("chat")?.split('|')
        val arinMainProvider = chatSelection?.getOrNull(0)?.let { runCatching { Provider.valueOf(it) }.getOrNull() } ?: settings.provider
        val arinMainModel = chatSelection?.getOrNull(1)?.takeIf { it.isNotBlank() } ?: settings.model(arinMainProvider).orEmpty()
        val arinMainApiId = chatSelection?.getOrNull(2).orEmpty()
        for (provider in listOf(Provider.Free, Provider.Claude, Provider.Gemini, Provider.ChatGPT, Provider.ClaudeCode)) {
            val key = settings.key(provider)
            if (provider.keyMissing(key)) continue
            val model = settings.model(provider)?.takeIf { it.isNotBlank() }
                ?: DefaultModels.of(provider).firstOrNull()?.id.orEmpty()
            if (model.isNotBlank() && !(provider == arinMainProvider && model == arinMainModel))
                add(GodmodeWorker("${provider.name}:$model", "${provider.label} · $model", provider, key, model))
        }
        settings.savedApis.forEach { api ->
            val key = settings.apiKey(api)
            val model = api.model.ifBlank { settings.modelFor(api.baseUrl) }
            if (model.isNotBlank() && !(arinMainProvider == Provider.Custom && model == arinMainModel && (arinMainApiId == api.slotId || (arinMainApiId.isBlank() && api.baseUrl == settings.customBaseUrl)))) {
                val format = runCatching { ApiFormat.valueOf(api.format) }.getOrDefault(ApiFormat.OpenAI)
                add(GodmodeWorker("API:${api.slotId}:$model", "${api.name.ifBlank { CustomApi.host(api.baseUrl) }} · $model", Provider.Custom, key, model, CustomApi.Endpoint(api.baseUrl.trimEnd('/'), format)))
            }
        }
        // Include the currently configured Custom API even if it has not been saved as a named endpoint.
        val customModel = settings.customModel
        if (customModel.isNotBlank() && !(arinMainProvider == Provider.Custom && customModel == arinMainModel)) {
            val ep = CustomApi.Endpoint(settings.customBaseUrl.trimEnd('/'), settings.customFormat)
            add(GodmodeWorker("Custom:${ep.baseUrl}:$customModel", "Custom API · $customModel", Provider.Custom, settings.key(Provider.Custom), customModel, ep))
        }
    }.distinctBy { it.id }

    suspend fun run(worker: GodmodeWorker, system: String, prompt: String): String = withContext(Dispatchers.IO) {
        val out = StringBuilder()
        Llm.stream(
            provider = worker.provider,
            key = worker.key,
            model = worker.model,
            system = system,
            turns = listOf(Turn(fromUser = true, text = prompt)),
            maxTokens = 4096,
            endpoint = worker.endpoint,
            conv = "godmode-${worker.id.hashCode()}-${System.nanoTime()}",
            boss = true,
        ).collect { delta ->
            if (delta is Delta.Text) out.append(delta.text)
        }
        out.toString()
    }

    // Settings exposes per-base-url model selection; this helper avoids changing the active Custom API.
    private fun Settings.modelFor(baseUrl: String): String = savedApis.firstOrNull { it.baseUrl == baseUrl }?.model.orEmpty()
}

@Composable
fun GodmodeManagerScreen(settings: Settings) {
    val manager = remember(settings) { GodmodeManager(settings) }
    val workers = remember { manager.availableWorkers() }
    var managerId by remember { mutableStateOf(workers.firstOrNull()?.id.orEmpty()) }
    val selected = remember { mutableStateListOf<String>().apply { workers.drop(1).take(4).forEach { add(it.id) } } }
    var managerMenu by remember { mutableStateOf(false) }
    var prompt by remember { mutableStateOf("") }
    var customInstruction by remember { mutableStateOf("You are G0DM0D3 Manager. You are the sole instructor in this tab. Plan the task, delegate to selected specialist models, compare their outputs, and clearly report uncertainty. Do not claim tools were executed unless they actually were.") }
    var results by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var managerPlan by remember { mutableStateOf("") }
    var synthesis by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("Manager ready. Select worker models to begin.") }
    val scope = rememberCoroutineScope()

    Column(Modifier.fillMaxSize().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("G0DM0D3 MANAGER", style = MaterialTheme.typography.titleLarge)
        Text("Independent instructor · Arin Main Model is not used in this tab", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        Text("Manager brain", style = MaterialTheme.typography.titleMedium)
        Box {
            OutlinedButton(onClick = { managerMenu = true }, enabled = workers.isNotEmpty()) {
                Text(workers.firstOrNull { it.id == managerId }?.label ?: "Choose Manager model")
            }
            DropdownMenu(expanded = managerMenu, onDismissRequest = { managerMenu = false }) {
                workers.forEach { worker ->
                    DropdownMenuItem(text = { Text(worker.label) }, onClick = {
                        managerId = worker.id
                        selected.remove(worker.id)
                        managerMenu = false
                    })
                }
            }
        }
        Text("Specialist worker models", style = MaterialTheme.typography.titleMedium)
        if (workers.isEmpty()) {
            Text("No usable worker models found. Add provider credentials/models in Arin Settings or save a Custom API first.", color = MaterialTheme.colorScheme.error)
        } else {
            LazyColumn(Modifier.heightIn(max = 180.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                items(workers, key = { it.id }) { worker ->
                    if (worker.id != managerId) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Checkbox(checked = worker.id in selected, onCheckedChange = { checked ->
                            if (checked && worker.id !in selected) selected.add(worker.id)
                            if (!checked) selected.remove(worker.id)
                        })
                        Text(worker.label, modifier = Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        OutlinedTextField(
            value = customInstruction,
            onValueChange = { customInstruction = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Manager instructions / persona") },
            minLines = 2,
            maxLines = 4,
        )
        Text("Prompt Lab: experiment with custom instructions and personas. Provider safety rules remain controlled by each provider.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(
            value = prompt,
            onValueChange = { prompt = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Your task") },
            minLines = 3,
            maxLines = 6,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = !running && prompt.isNotBlank() && selected.isNotEmpty(), onClick = {
                running = true
                results = emptyList()
                managerPlan = ""
                synthesis = ""
                status = "G0DM0D3 Manager is planning the task…"
                val chosen = workers.filter { it.id in selected }
                val managerWorker = workers.firstOrNull { it.id == managerId }
                scope.launch {
                    val system = "You are G0DM0D3 Manager, the sole primary instructor in this dedicated tab. You are not Arin's Main Model. Analyze the user's objective, identify requirements and risks, and write a concise execution brief for specialist models. Do not claim tools were executed. " + customInstruction.trim()
                    val plan = if (managerWorker != null) runCatching {
                        manager.run(managerWorker, system, "Create an execution brief for this task. State the objective, constraints, important questions, and what each specialist should investigate.\n\nUSER TASK:\n${prompt.trim()}")
                    }.getOrElse { "Manager planning failed: ${it.message}. Workers will receive the original task." } else "No Manager model selected; workers will receive the original task."
                    managerPlan = plan
                    status = "Manager plan ready. Delegating to ${chosen.size} specialist model(s)…"
                    val replies = chosen.map { worker ->
                        async(Dispatchers.IO) {
                            val answer = runCatching {
                                manager.run(worker, "You are a specialist worker reporting to G0DM0D3 Manager. Follow the execution brief and return evidence, reasoning and limitations. Do not claim tools were executed unless you actually executed them.",
                                    "MANAGER EXECUTION BRIEF:\n$plan\n\nUSER TASK:\n${prompt.trim()}")
                            }.getOrElse { "ERROR: ${it.message ?: it::class.java.simpleName}" }
                            worker.label to answer
                        }
                    }.awaitAll()
                    results = replies
                    status = "Completed ${replies.count { !it.second.startsWith("ERROR:") }} of ${replies.size} worker calls. Manager can now synthesize the comparison."
                    running = false
                }
            }) { Text(if (running) "Running…" else "Run model race") }
            OutlinedButton(enabled = !running, onClick = { results = emptyList(); managerPlan = ""; synthesis = ""; prompt = "" }) { Text("Clear") }
        }
        if (results.isNotEmpty()) {
            OutlinedButton(enabled = !running && managerId.isNotBlank(), onClick = {
                val managerWorker = workers.firstOrNull { it.id == managerId } ?: return@OutlinedButton
                running = true
                status = "G0DM0D3 Manager is evaluating and synthesizing worker responses…"
                scope.launch {
                    val report = results.joinToString("\n\n") { (name, answer) -> "MODEL: $name\nRESPONSE:\n$answer" }
                    synthesis = runCatching {
                        manager.run(managerWorker,
                            "You are G0DM0D3 Manager, the final decision-maker. Compare the specialist responses, identify agreement and disagreement, assess factual support, and produce one useful synthesized answer. Do not invent tool execution or claim certainty unsupported by the responses.",
                            "USER TASK:\n${prompt.trim()}\n\nSPECIALIST RESPONSES:\n$report")
                    }.getOrElse { "Manager synthesis failed: ${it.message}" }
                    status = "Manager evaluation finished."
                    running = false
                }
            }) { Text("Manager: compare & synthesize") }
        }
        Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
        Divider()
        Text("Model comparison", style = MaterialTheme.typography.titleMedium)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (managerPlan.isNotBlank()) Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Manager's execution plan", style = MaterialTheme.typography.titleSmall)
                    Text(managerPlan, style = MaterialTheme.typography.bodySmall)
                }
            }
            if (synthesis.isNotBlank()) Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("G0DM0D3 Manager's final synthesis", style = MaterialTheme.typography.titleSmall)
                    Text(synthesis, style = MaterialTheme.typography.bodySmall)
                }
            }
            results.forEach { (name, answer) ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(name, style = MaterialTheme.typography.titleSmall)
                        Text(answer, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}
