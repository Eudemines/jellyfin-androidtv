import org.gradle.api.Project
import java.util.Properties

/**
 * Helper function to retrieve configuration variable values
 */
fun Project.getProperty(name: String): String? {
	// sample.var --> SAMPLE_VAR
	val environmentName = name.uppercase().replace(".", "_")

	val localPropertiesFile = rootProject.file("local.properties")
	val localProps = if (localPropertiesFile.exists()) Properties().apply {
		localPropertiesFile.inputStream().use { load(it) }
	} else null

	return findProperty(name)?.toString()
		?: System.getenv(environmentName)
		?: localProps?.getProperty(name)?.toString()
		?: null
}
