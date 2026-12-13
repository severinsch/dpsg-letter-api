package dpsg.services

import dpsg.LetterConfigModel
import dpsg.Role
import kotlinx.io.IOException
import java.io.File
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory

const val LATEXMK_TIMEOUT_SECONDS = 50L

fun buildLetter(config: LetterConfigModel): ByteArray? {
    validateConfig(config)

    val contentFile = createContentFile(config)
    val settingsFile = createSettingsFile(config)

    // create a separate build dir per request, so concurrent requests don't overwrite each other's files
    val buildDir = createTempDirectory("letter").toFile()
    try {
        return compileLetter(config, buildDir, contentFile, settingsFile)
    } finally {
        buildDir.deleteRecursively()
    }
}

private fun compileLetter(config: LetterConfigModel, buildDir: File, contentFile: String, settingsFile: String): ByteArray? {
    // copy latex files to build dir
    val resourceBasePath = System.getenv("RESOURCES_BASE_PATH") ?: "/app/resources"

    val latexDir = File(resourceBasePath, "/latex")
    latexDir.copyRecursively(buildDir, true)

    // copy logo file
    val logoSettings = LOGO_SETTINGS[config.logo] ?: throw IllegalStateException("Logo settings not found")
    val logoFile = File(resourceBasePath, logoSettings.file)
    if (!logoFile.exists()) {
        throw IllegalStateException("Logo file not found: ${logoFile.absolutePath}")
    }
    val logoBuildPath = File(buildDir, "pictures/logos/${logoFile.name}")
    logoFile.copyTo(logoBuildPath, overwrite = true)

    // add content and settings files
    val contentPath = File(buildDir, "generated")
    contentPath.mkdirs()
    File(contentPath, "content.tex").writeText(contentFile)
    File(contentPath, "settings.tex").writeText(settingsFile)

    // run latexmk, using latexmk instead of pdflatex to ensure multiple compilations if necessary (e.g. for first compile in empty dir)
    // latexmk -no-shell-escape -pdf -output-directory=out -interaction=nonstopmode -halt-on-error -file-line-error main.tex
    val cmd = arrayOf(
        "latexmk",
        "-no-shell-escape",
        "-pdf",
        "-output-directory=out",
        "-interaction=nonstopmode",
        "-halt-on-error",
        "-file-line-error",
        "main.tex"
    )
    // use build dir as working directory
    val latexmkLog = File(buildDir, "latexmk.log")
    try {
        val process =
            ProcessBuilder(*cmd)
                .apply {
                    directory(buildDir)

                    redirectErrorStream(true)
                    redirectOutput(latexmkLog)
                }
                .start()

        if (!process.waitFor(LATEXMK_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            println("latexmk timed out after $LATEXMK_TIMEOUT_SECONDS seconds")
            return null
        }

        if (process.exitValue() != 0) {
            println("Error when running latexmk: ${latexmkLog.readText().takeLast(5000)}")
            return null
        } else {
            // read pdf into memory, since the build dir is deleted afterwards
            return File(buildDir, "out/main.pdf").readBytes()
        }

    } catch (e: IOException) {
        e.printStackTrace()
        return null
    }
}

fun sanitizeForLatex(input: String): String {
    // replace special characters with LaTeX-safe equivalents
    return input
        .replace("\\", "\\textbackslash ")  // order important here
        .replace("{", "\\{")
        .replace("}", "\\}")
        .replace("&", "\\&")
        .replace("%", "\\%")
        .replace("$", "\\$")
        .replace("^", "\\textasciicircum{}")
        .replace("~", "\\textasciitilde{}")
        .replace("_", "\\_")
}

fun validateConfig(config: LetterConfigModel) {
    if (config.title.isBlank() || config.content.isBlank() || config.place.isBlank() || config.address.isBlank() || config.organizationName.isBlank()) {
        throw IllegalStateException("All fields must be filled")
    }
    if (config.people.size < 2) {
        throw IllegalStateException("There must be at least two people in the Vorstand")
    }
}

fun createContentFile(config: LetterConfigModel): String {
    val tocString = """
        ```{=latex}
        \tableofcontents
        ```
    """.trimIndent()
    val content = if (config.includeTableOfContents) {
        config.content.replace("[toc]", tocString).replace("[agenda]", tocString)
    } else {
        config.content
    }

    val tex = convertMarkdownToLatex(content) ?: return ""
    return "\\lettertitle{${sanitizeForLatex(config.title)}}\n\n${tex.replace("\"", "``")}"
}

fun convertMarkdownToLatex(content: String): String? {
    val buildDir = File(System.getProperty("user.dir"))

    val luaFilterBasePath = System.getenv("LUA_FILTERS_BASE_PATH") ?: "/app/lua_filters"
    val cmd = arrayOf(
        "pandoc",
        "--lua-filter=${luaFilterBasePath}/table_fix.lua",
        "--lua-filter=${luaFilterBasePath}/name_coloring.lua",
        "--lua-filter=${luaFilterBasePath}/metadata_table.lua",
        "--lua-filter=${luaFilterBasePath}/checkboxes.lua",
        "--wrap=preserve",
        // -task_lists: "- [ ] item" stays plain text for checkboxes.lua instead of becoming a Unicode ☐
        "-f", "markdown+lists_without_preceding_blankline+hard_line_breaks+citations-task_lists",
        "-t", "latex"
    )

    val errorFile = File.createTempFile("pandoc", ".err")
    try {
        val process =
            ProcessBuilder(*cmd)
                .apply {
                    directory(buildDir)

                    redirectOutput(ProcessBuilder.Redirect.PIPE)
                    redirectError(errorFile)
                }
                .start()

        process.outputStream.bufferedWriter().use {
            it.write(content)
            it.flush()
        }

        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        val error = errorFile.readText()

        if (exitCode != 0) {
            println("Error: $error")
        } else {
            return output
        }

    } catch (e: IOException) {
        e.printStackTrace()
    } finally {
        errorFile.delete()
    }
    return null
}

fun createSettingsFile(config: LetterConfigModel): String {
    fun createBooleanSetting(name: String, value: Boolean): String {
        val creationStmnt = "\\newboolean{$name}"
        val settingStmnt = "\\setboolean{$name}{$value}"
        return "$creationStmnt\n$settingStmnt"
    }

    var settingsFile = ""

    // set booleans
    val signUp = createBooleanSetting("includeSignUp", config.includeSignUp)
    val frontPage = createBooleanSetting("includeFrontPage", config.includeFrontPage)
    val holidayLaw = createBooleanSetting("includeHolidayLawPage", config.includeHolidayLawPage)
    val abroadClause = createBooleanSetting("signUpIncludeAbroadClause", config.signUpIncludeAbroadClause)
    settingsFile += "$signUp\n$frontPage\n$holidayLaw\n$abroadClause\n"

    // set date
    val formatter = DateTimeFormatter.ofPattern("dd.MM.yyyy")
    val formattedDate = config.date.format(formatter)
    val currentDateCommand = "\\newcommand{\\currentDate}{$formattedDate}"
    settingsFile += currentDateCommand + "\n"

    // set sidebar information
    val place = "\\newcommand{\\place}{${sanitizeForLatex(config.place)}}"
    val address = "\\newcommand{\\address}{${sanitizeForLatex(config.address)}}"
    val orgName = "\\newcommand{\\orgName}{${sanitizeForLatex(config.organizationName)}}"
    // only set website if it is provided
    val website = if (config.website != null) "\\newcommand{\\website}{${sanitizeForLatex(config.website)}}\n" else ""
    settingsFile += "$place\n$address\n$orgName\n$website"


    val indexToWord = mapOf(0 to "One", 1 to "Two", 2 to "Three")
    fun getRoleName(role: Role): String {
        return when (role) {
            Role.Vorstand -> "Stammesvorsitzender"
            Role.Vorstaendin -> "Stammesvorsitzende"
            Role.Kurat -> "Kurat"
            Role.Kuratin -> "Kuratin"
        }
    }
    for ((index, person) in config.people.withIndex()) {
        val name = "\\newcommand{\\person${indexToWord[index]}Name}{${sanitizeForLatex(person.name)}}"
        val role = "\\newcommand{\\person${indexToWord[index]}Role}{${getRoleName(person.role)}}"
        // email is optional, an empty value is skipped in the sidebar
        val email = "\\newcommand{\\person${indexToWord[index]}Email}{${sanitizeForLatex(person.email?.trim() ?: "")}}"
        val phone = if (person.phone != null) "\\newcommand{\\person${indexToWord[index]}Phone}{${sanitizeForLatex(person.phone)}}\n" else ""
        settingsFile += "$name\n$role\n$email\n$phone"
    }

    val bankInfo = if (config.bankInformation != null) (
            "\\newcommand{\\bankOrgName}{${sanitizeForLatex(config.bankInformation.orgName)}}\n" +
            "\\newcommand{\\bankName}{${sanitizeForLatex(config.bankInformation.bankName)}}\n" +
            "\\newcommand{\\iban}{${sanitizeForLatex(config.bankInformation.iban)}}\n"
    ) else ""
    settingsFile += bankInfo

    val logoSettings = LOGO_SETTINGS[config.logo] ?: throw IllegalStateException("Logo settings not found")
    val logoFile = "\\newcommand{\\logoFile}{${logoSettings.file}}"
    val logoWidth = "\\newcommand{\\logoWidth}{${logoSettings.width}}"
    val logoXShift = "\\newcommand{\\logoShiftX}{${logoSettings.xShift}}"
    val logoYShift = "\\newcommand{\\logoShiftY}{${logoSettings.yShift}}"
    settingsFile += "$logoFile\n$logoWidth\n$logoXShift\n$logoYShift\n"

    return settingsFile
}