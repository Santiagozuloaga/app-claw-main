package verify

// Arnés de invariantes de fuente: ningún contenedor perezoso (LazyColumn/LazyRow/LazyGrid)
// dentro de un contenedor con verticalScroll. Ese anidamiento lanza
// IllegalStateException al medir (altura máxima infinita) y sólo se ve en pantalla:
// compile.sh no compila ui/screens, así que sin este barrido el defecto es invisible
// fuera del dispositivo. Detectado en el Vivo el 18-10 leyendo files/claw_crash_log.txt.
//
// Ejecutar: bash run.sh verify.VerifyScrollNestingKt

private var failures = 0

private fun check(name: String, condition: Boolean, detail: String) {
    if (condition) println("  PASS  $name -> $detail")
    else { failures++; println("  FAIL  $name -> $detail") }
}

private val RAICES_APP = listOf(
    "../../app/src/main/java/com/example/clawcode",
    "../app-claw-main/app/src/main/java/com/example/clawcode",
    "app-claw-main/app/src/main/java/com/example/clawcode"
)

private fun raizApp(): java.io.File =
    RAICES_APP.map { java.io.File(it) }.firstOrNull { it.isDirectory }
        ?: error("no se encuentra el arbol de la app desde ${System.getProperty("user.dir")}")

private fun sinComentarios(s: String): String = s
    .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), " ")
    .lines().joinToString("\n") { it.substringBefore("//") }

private fun sinLiterales(s: String): String =
    Regex("\"(?:[^\"\\\\]|\\\\.)*\"").replace(s, " \"\" ")

private val PEREZOSO = Regex("""\bLazy(?:Column|Row|Grid|StaggeredGrid)\s*\(""")

/** Devuelve "fichero:linea" por cada contenedor perezoso anidado en un scroll vertical. */
private fun anidamientos(src: String): List<Int> {
    val lineas = sinLiterales(sinComentarios(src)).lines()
    val hallazgos = mutableListOf<Int>()
    for (i in lineas.indices) {
        if (!lineas[i].contains("verticalScroll")) continue
        var apertura = -1
        var j = i
        while (j <= i + 6 && j < lineas.size) {
            if (lineas[j].trimEnd().endsWith("{")) { apertura = j; break }
            j++
        }
        if (apertura < 0) continue
        var profundidad = 0
        var k = apertura
        while (k < lineas.size) {
            val l = lineas[k]
            if (k > apertura && PEREZOSO.containsMatchIn(l)) hallazgos.add(k + 1)
            for (c in l) if (c == '{') profundidad++ else if (c == '}') profundidad--
            if (profundidad <= 0) break
            k++
        }
    }
    return hallazgos
}

private val FIXTURE_MALO = """
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
    ) {
        Text("arriba")
        LazyColumn(modifier = Modifier.fillMaxWidth()) {
            items(lista) { Fila(it) }
        }
    }
""".trimIndent()

private val FIXTURE_BUENO = """
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
    ) {
        Text("arriba")
        Column(modifier = Modifier.fillMaxWidth()) {
            lista.forEach { Fila(it) }
        }
    }
""".trimIndent()

private val FIXTURE_HERMANO = """
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
    ) {
        Text("arriba")
    }
    LazyColumn(modifier = Modifier.fillMaxWidth()) {
        items(lista) { Fila(it) }
    }
""".trimIndent()

fun main() {
    println("=== VerifyScrollNesting: contenedores perezosos dentro de verticalScroll ===")

    val malo = anidamientos(FIXTURE_MALO)
    check("VS-1 el escaner detecta el anidamiento real", malo.size == 1,
        "hallazgos=${malo.size} en_linea=${malo.firstOrNull()}")

    val bueno = anidamientos(FIXTURE_BUENO)
    check("VS-2 la sustitucion por Column+forEach es limpia", bueno.isEmpty(), "hallazgos=${bueno.size}")

    val hermano = anidamientos(FIXTURE_HERMANO)
    check("VS-3 un LazyColumn hermano del scroll no es un falso positivo", hermano.isEmpty(),
        "hallazgos=${hermano.size}")

    val comentario = anidamientos(
        "// No LazyColumn: dentro de un verticalScroll la altura es infinita\n" + FIXTURE_BUENO
    )
    check("VS-4 un comentario que menciona el patron no cuenta como codigo", comentario.isEmpty(),
        "hallazgos=${comentario.size}")

    val puente = raizApp().resolve("ui/screens/OpenClawOllamaScreen.kt").readText()
    val diseno = raizApp().resolve("ui/screens/JarvisAgentDesignerScreen.kt").readText()
    check("VS-5 'Puente Ollama' ya no anida la lista de demo", anidamientos(puente).isEmpty(),
        "hallazgos=${anidamientos(puente)}")
    check("VS-6 'Disenador de agente' ya no anida la lista de adjuntos",
        anidamientos(diseno).isEmpty(), "hallazgos=${anidamientos(diseno)}")

    check("VS-7 las dos listas sustituidas siguen renderizando su colecion",
        Regex("""waMessages\.forEach\s*\{""").containsMatchIn(sinComentarios(puente)) &&
            Regex("""fileAttachments\.forEach\s*\{""").containsMatchIn(sinComentarios(diseno)),
        "forEach presente en los dos ficheros")

    // Dientes sobre codigo real: el mismo escaner tiene que romper la reparacion si se revierte.
    val sabotaje = puente.replace(
        "        Column(\n            verticalArrangement = Arrangement.spacedBy(10.dp),",
        "        LazyColumn(\n            verticalArrangement = Arrangement.spacedBy(10.dp),"
    )
    val sab = anidamientos(sabotaje)
    check("VS-8 reintroducir el LazyColumn en el fichero real vuelve a dar FAIL",
        sabotaje != puente && sab.size == 1,
        "aplicado=${sabotaje != puente} hallazgos=${sab.size} linea=${sab.firstOrNull()}")

    val ofensores = mutableListOf<String>()
    var analizados = 0
    raizApp().walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
        analizados++
        anidamientos(f.readText()).forEach { ofensores.add("${f.name}:$it") }
    }
    check("VS-9 el barrido completo del arbol no deja ningun anidamiento",
        ofensores.isEmpty(), "ofensores=${ofensores.take(4)}")
    check("VS-10 el barrido no se declara victorioso sobre un arbol vacio",
        analizados >= 40, "ficheros .kt analizados=$analizados")

    println(if (failures == 0) "\nRESULTADO SCROLL-ANIDAMIENTO: 0 FAIL"
    else "\nRESULTADO SCROLL-ANIDAMIENTO: $failures FAIL")
    if (failures != 0) kotlin.system.exitProcess(1)
}
