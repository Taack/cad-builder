package org.taack.cad.step.part21

import groovy.transform.CompileStatic
import org.antlr.v4.runtime.BaseErrorListener
import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import org.antlr.v4.runtime.RecognitionException
import org.antlr.v4.runtime.Recognizer
import org.antlr.v4.runtime.atn.PredictionMode
import org.taack.cad.step.antlr.StepFileLexer
import org.taack.cad.step.antlr.StepFileParser
import org.taack.cad.step.antlr.StepFileParser.ParameterContext
import org.taack.cad.step.antlr.StepFileParser.SimpleRecordContext

/**
 * The entities of a STEP file, by id, and the records of its header (FILE_NAME, FILE_SCHEMA...).
 */
@CompileStatic
final class StepData {
    final Map<String, List<Object>> header = [:]
    private final Map<Long, Entity> entities = new HashMap<>()

    private StepData() {}

    static StepData read(File file) {
        if (!file.file) throw new IllegalArgumentException("No such STEP file: ${file}")
        StepFileLexer lexer = new StepFileLexer(CharStreams.fromPath(file.toPath()))
        StepFileParser parser = new StepFileParser(new CommonTokenStream(lexer))
        def errors = new BaseErrorListener() {
            @Override
            void syntaxError(Recognizer<?, ?> recognizer, Object symbol, int line, int column, String msg, RecognitionException e) {
                throw new IllegalArgumentException("$file.name:$line:$column: $msg")
            }
        }
        [lexer, parser].each { Recognizer r -> r.removeErrorListeners(); r.addErrorListener(errors) }
        // the grammar is LL(1) but for the typed parameters: SLL is enough, and much faster on big files
        parser.interpreter.predictionMode = PredictionMode.SLL
        StepFileParser.ExchangeFileContext tree = parser.exchangeFile()
        StepData data = new StepData()
        for (SimpleRecordContext r in tree.headerSection().simpleRecord()) data.header[r.KEYWORD().text] = parameters(r)
        for (StepFileParser.DataSectionContext section in tree.dataSection()) {
            for (StepFileParser.EntityInstanceContext e in section.entityInstance()) {
                long id = e.INSTANCE_NAME().text.substring(1).toLong()
                Map<String, List<Object>> records = new LinkedHashMap<>()
                List<SimpleRecordContext> simple = e.simpleRecord() ? [e.simpleRecord()] : e.complexRecord().simpleRecord()
                for (SimpleRecordContext r in simple) records[r.KEYWORD().text] = parameters(r)
                data.entities[id] = new Entity(id, records)
            }
        }
        data
    }

    private static List<Object> parameters(SimpleRecordContext r) {
        r.parameterList() ? r.parameterList().parameter().collect { ParameterContext p -> value(p) } : []
    }

    private static Object value(ParameterContext p) {
        switch (p) {
            case StepFileParser.ReferenceContext:
                return new Entity.Ref(p.text.substring(1).toLong())
            case StepFileParser.RealContext:
                return p.text.toDouble()
            case StepFileParser.IntegerContext:
                return p.text.toLong()
            case StepFileParser.StringContext:
                return string(p.text)
            case StepFileParser.EnumerationContext:
                return new Entity.EnumValue(p.text.substring(1, p.text.length() - 1))
            case StepFileParser.ListContext:
                StepFileParser.ParameterListContext l = ((StepFileParser.ListContext) p).parameterList()
                return l ? l.parameter().collect { ParameterContext e -> value(e) } : []
            case StepFileParser.TypedContext:
                StepFileParser.TypedContext t = (StepFileParser.TypedContext) p
                return new Entity.Typed(t.KEYWORD().text, value(t.parameter()))
            case StepFileParser.DerivedContext:
                return Entity.DERIVED
            case StepFileParser.BinaryContext:
                return p.text
            default:
                return null
        }
    }

    // Quotes are doubled in a string; the \X2\...\X0\ encoding of Unicode characters is decoded
    private static String string(String quoted) {
        String s = quoted.substring(1, quoted.length() - 1).replace("''", "'")
        s.replaceAll('\\\\X2\\\\([0-9A-Fa-f]+)\\\\X0\\\\') { List<String> m ->
            m[1].toList().collate(4)*.join().collect { String hex -> (char) Integer.parseInt(hex, 16) }.join()
        }
    }

    Entity getAt(long id) {
        Entity e = entities[id]
        if (e == null) throw new IllegalArgumentException("No entity #$id")
        e
    }

    Entity getAt(Entity.Ref ref) {
        ref == null ? null : getAt(ref.id())
    }

    /**
     * @return The entity a parameter refers to, null when it is unset or derived
     */
    Entity ref(Object parameter) {
        parameter instanceof Entity.Ref ? getAt((Entity.Ref) parameter) : null
    }

    List<Entity> refs(Object list) {
        list instanceof List ? ((List) list).findResults { Object p -> ref(p) } as List<Entity> : []
    }

    Collection<Entity> getAll() {
        entities.values()
    }

    List<Entity> all(String type) {
        entities.values().findAll { Entity e -> e.is(type) }.sort { Entity e -> e.id }
    }

    static double number(Object parameter) {
        if (parameter instanceof Entity.Typed) return number(((Entity.Typed) parameter).value())
        if (!(parameter instanceof Number)) throw new IllegalArgumentException("Not a number: $parameter")
        ((Number) parameter).doubleValue()
    }

    static boolean bool(Object parameter) {
        parameter instanceof Entity.EnumValue && ((Entity.EnumValue) parameter).name() == 'T'
    }

    static String text(Object parameter) {
        parameter instanceof String ? (String) parameter : null
    }

    static String enumName(Object parameter) {
        parameter instanceof Entity.EnumValue ? ((Entity.EnumValue) parameter).name() : null
    }
}
