package org.taack.cad.step

import groovy.transform.CompileStatic
import org.taack.cad.dsl.CadDsl
import org.taack.cad.dsl.CadScript
import org.taack.cad.dsl.Measures
import org.taack.cad.step.emit.ScriptWriter
import org.taack.cad.step.emit.ScriptWriter.Conversion

import static org.taack.cad.dsl.CadDsl.cd

/**
 * Converts STEP files to CAD DSL classes: step2dslNative &lt;file.step&gt; [directory] [--check]
 * <p>
 * The STEP file is read here, with no CAD kernel: its products make the assembly tree, each part written once with
 * its color, and each solid is recognized from its faces (see {@link org.taack.cad.step.recognize.Recognizer}). The
 * class written has a static method per part, and one for the assembly; a script beside it displays the model.
 */
@CompileStatic
final class StepToDslNative {
    private StepToDslNative() {}

    /**
     * @param className Name of the class written, the one of the file in PascalCase by default
     */
    static Conversion convert(File step, String className = null) {
        StepModel model = StepModel.read(step)
        ScriptWriter.write(model, className ?: ScriptWriter.identifier(step.name.replaceFirst(/\.[^.]*$/, ''), true))
    }

    /**
     * Writes the class and its script, &lt;ClassName&gt;.groovy and &lt;ClassName&gt;Main.groovy, in the directory
     * @return The script
     */
    static File write(Conversion c, File directory) {
        directory.mkdirs()
        new File(directory, "${c.className()}.groovy").text = c.classSource()
        c.companions().each { String name, String source -> new File(directory, "${name}.groovy").text = source }
        File main = new File(directory, "${c.className()}Main.groovy")
        main.text = c.mainSource()
        main
    }

    /**
     * How far what a script builds is from its STEP file
     * @param volume The volume of the symmetric difference of both, relative to the STEP volume, found by booleans
     * @param measures The largest difference of their volumes, their areas and their centers (relative to the size of
     *                 the STEP model)
     */
    @CompileStatic
    static record Difference(double volume, double measures) {
        /**
         * Whether the booleans failed: the kernel may return a solid uncut when two solids share their faces (as the
         * same B-spline faces split in other places), the measures then the same, the volume of the difference not
         */
        boolean isBooleansFailed() { volume > 1e-3 && measures < 1e-6 }

        /** The difference found: the one of the measures when the booleans failed */
        double getValue() { booleansFailed ? measures : volume }
    }

    /**
     * Runs the script with the kernel of the DSL, and compares what it builds with the STEP file
     * @return The difference, its value 0 when the script rebuilds the STEP file exactly
     */
    static Difference compare(File step, File script) {
        File built = File.createTempFile('step2dsl-', '.step')
        try {
            CadScript.run(script, [built.path])
            Measures a = imported(step).measure(), b = imported(built).measure()
            double extra = imported(built).cut { importStep(step.absolutePath) }.measure().volume
            double missing = imported(step).cut { importStep(built.absolutePath) }.measure().volume
            double size = Math.max(a.size.x, Math.max(a.size.y, a.size.z))
            double measures = [Math.abs(a.volume - b.volume) / a.volume, Math.abs(a.area - b.area) / a.area,
                               a.center.distance(b.center) / size].max()
            new Difference((extra + missing) / a.volume, measures)
        } finally {
            built.delete()
        }
    }

    /**
     * @return The difference of what the script builds from the STEP file (see {@link #compare}): 0 when the script
     * rebuilds the STEP file exactly
     */
    static double check(File step, File script) {
        compare(step, script).value
    }

    private static CadDsl imported(File step) {
        CadDsl s = cd()
        s.importStep(step.absolutePath)
        s
    }

    static void main(String[] args) {
        List<String> files = args.findAll { !it.startsWith('-') }
        boolean checking = '--check' in args
        if (!files || files.size() > 2 || args.any { it.startsWith('-') && it != '--check' }) {
            System.err.println '''\
                Usage: step2dslNative <file.step> [directory] [--check]
                Writes <Name>.groovy, the class rebuilding the STEP file, and <Name>Main.groovy, the script displaying it,
                in the directory (the current one by default).
                --check runs the script, and prints how far what it builds is from the STEP file.'''.stripIndent()
            System.exit(args.any { it in ['-h', '--help'] } ? 0 : 2)
        }
        File step = new File(files[0])
        File main = write(convert(step), new File(files.size() > 1 ? files[1] : '.'))
        System.err.println "step2dslNative: wrote ${main.parentFile.absoluteFile.toPath().normalize()}/${main.name - 'Main.groovy'}.groovy and ${main.name}"
        if (checking) {
            try {
                Difference d = compare(step, main)
                String percent = String.format(Locale.ROOT, '%.4g', d.value * 100)
                if (d.booleansFailed) {
                    System.err.println "step2dslNative: the booleans of the kernel failed to compare the script with ${step.name}; their volumes, areas and centers differ by $percent %"
                } else {
                    System.err.println "step2dslNative: the script differs from ${step.name} by $percent % of its volume"
                }
            } catch (RuntimeException e) {
                System.err.println "step2dslNative: the script could not be built: ${e.message}"
                System.exit(1)
            }
        }
        System.exit(0)
    }
}
