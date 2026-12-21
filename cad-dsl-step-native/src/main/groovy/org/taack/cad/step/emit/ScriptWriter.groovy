package org.taack.cad.step.emit

import groovy.transform.CompileStatic
import org.taack.cad.dsl.Color
import org.taack.cad.dsl.geom.Trsf
import org.taack.cad.dsl.geom.Vec
import org.taack.cad.dsl.geom.Vec2d
import org.taack.cad.step.StepModel
import org.taack.cad.step.StepModel.Product
import org.taack.cad.step.StepModel.Usage
import org.taack.cad.dsl.geom.Frame
import org.taack.cad.step.brep.Coedge
import org.taack.cad.step.brep.ConeSurface
import org.taack.cad.step.brep.ConicCurve
import org.taack.cad.step.brep.Curve
import org.taack.cad.step.brep.ExtrusionSurface
import org.taack.cad.step.brep.Face
import org.taack.cad.step.brep.Geometry
import org.taack.cad.step.brep.LineCurve
import org.taack.cad.step.brep.Loop
import org.taack.cad.step.brep.PlaneSurface
import org.taack.cad.step.brep.Solid
import org.taack.cad.step.brep.SphereSurface
import org.taack.cad.step.brep.SplineCurve
import org.taack.cad.step.brep.SplineSurface
import org.taack.cad.step.brep.Surface
import org.taack.cad.step.brep.TorusSurface
import org.taack.cad.step.emit.Literals.Role
import org.taack.cad.step.recognize.BoxShape
import org.taack.cad.step.recognize.Circular
import org.taack.cad.step.recognize.ConeShape
import org.taack.cad.step.recognize.Congruence
import org.taack.cad.step.recognize.FilletShape
import org.taack.cad.step.recognize.Loop2d
import org.taack.cad.step.recognize.Op
import org.taack.cad.step.recognize.Plan
import org.taack.cad.step.recognize.PrismShape
import org.taack.cad.step.recognize.Profile
import org.taack.cad.step.recognize.Recognizer
import org.taack.cad.step.recognize.RevolutionShape
import org.taack.cad.step.recognize.Seg
import org.taack.cad.step.recognize.Shape
import org.taack.cad.step.recognize.ShellShape
import org.taack.cad.step.recognize.Shapes
import org.taack.cad.step.recognize.SphereShape
import org.taack.cad.dsl.svg.SvgContour
import org.taack.cad.dsl.svg.SvgReader

import static java.lang.Math.*

/**
 * Writes the class rebuilding a STEP model with the DSL, in the style of the models written by hand: a static
 * method per part, one for the assembly, constants for what is written more than once, and loops for the shapes
 * repeated in a part.
 */
@CompileStatic
final class ScriptWriter {
    /** The class, and the script beside it that displays the model, or writes it to its argument */
    @CompileStatic
    /**
     * The class, its main script, and the classes holding the B-splines when they are too many for one class (a class
     * holds at most 65535 constants): their name, their source
     */
    static record Conversion(String className, String classSource, String mainSource, Map<String, String> companions) {}

    // the most segments of a loop written edge by edge, more are a path of an SVG drawing
    private static final int SVG_SEGMENTS = 8
    // the most faces of a shell in a method
    private static final int FACES_PER_CLASS = 50
    // the most characters of B-splines in a class
    private static final int SPLINES_PER_CLASS = 200_000

    // Names the DSL already gives, that a method of a part must not hide in its closures
    private static final Set<String> RESERVED = ['box', 'cylinder', 'cone', 'sphere', 'torus', 'part', 'place', 'assembly',
                                                 'position', 'direction', 'face', 'cut', 'fuse', 'common', 'wire',
                                                 'helix', 'path', 'wing', 'plate', 'body', 'cd', 'param', 'main', 'run',
                                                 'translate', 'rotate', 'mirror', 'display', 'measure', 'check'] as Set

    private final StepModel model
    private final String className
    private final Literals literals = new Literals()
    // the parts, a solid each, and their methods
    private final Map<Solid, String> methods = new LinkedHashMap<>()
    private final Map<Solid, Plan> plans = [:]
    // the solids written from another one
    private Map<Solid, Congruence> derived = [:]
    private final Map<Solid, Product> owners = [:]
    // the names of the methods, and the ones given while writing
    private final Set<String> names = [] as Set<String>
    private final Set<String> local = [] as Set<String>
    // lists of positions of the shapes repeated
    private final Map<String, List<Vec>> positions = new LinkedHashMap<>()
    private final Map<String, String> profiles = new LinkedHashMap<>()
    // the B-spline curves and surfaces of the shells: their expression, their constant
    private final Map<String, String> splines = new LinkedHashMap<>()
    // the size of the B-splines in the pass before, whether they go in classes apart, and the one written to
    // the variables of the shell being written: expression -> variable
    private Map<String, String> shellNames = [:]
    // the classes of the faces of shells with many faces: their name, their source
    private final Map<String, String> faceClasses = new LinkedHashMap<>()
    private int splinesSize
    private boolean splinesApart
    private int splineClass
    private int splineClassSize
    private final Map<Color, String> colors = new LinkedHashMap<>()
    private boolean pointHelper
    private String assemblyMethod
    private Code out
    // the direction of the primitives of the solid being written, which stays set
    private Vec direction

    private ScriptWriter(StepModel model, String className) {
        this.model = model
        this.className = className
    }

    static Conversion write(StepModel model, String className) {
        new ScriptWriter(model, className).write()
    }

    private Conversion write() {
        if (!model.roots) throw new IllegalArgumentException("$model.fileName: no solid found")
        model.roots.each { Product p -> collect(p, [] as Set<Long>) }
        // the solids the same as another one but for a move, a mirror or a scale are written from it
        derived = Congruence.find(methods.keySet().toList())
        methods.keySet().each { Solid s -> if (!derived.containsKey(s)) plans[s] = Recognizer.plan(s) }
        if (!singlePart) {
            String a = identifier(rootName(), false)
            assemblyMethod = names.contains(a) ? a + 'Assembly' : a
            names << assemblyMethod
        }
        String body = null
        Literals.Pass.values().each {
            out = new Code()
            positions.clear()
            profiles.clear()
            splines.clear()
            faceClasses.clear()
            // apart too when the faces are: they call them
            splinesApart = splinesSize > SPLINES_PER_CLASS || plans.values().any { Plan p ->
                p.ops.any { Op o -> o.shape() instanceof ShellShape && ((ShellShape) o.shape()).solid.faces.size() > FACES_PER_CLASS }
            }
            splinesSize = 0
            splineClass = 1
            splineClassSize = 0
            colors.clear()
            local.clear()
            body = writeBody()
            literals.next()
        }
        String entry = singlePart ? methods.values().first() : assemblyMethod
        Code c = new Code()
        c.line('/**')
        c.line(" * ${model.fileName}, converted by step2dslNative, in millimeters.")
        List<String> notes = plans.collectMany { Solid s, Plan p -> p.notes.collect { String n -> "${methods[s]}: $n".toString() } }
        if (notes) {
            c.line(' * <p>')
            c.line(' * Not exact:')
            c.line(' * <ul>')
            notes.each { String n -> c.line(" *     <li>$n</li>") }
            c.line(' * </ul>')
        }
        c.line(' */')
        c.line('@CompileStatic')
        c.block("class $className") {
            List<String> constants = literals.declarations() + colors.collect { Color col, String name ->
                "private static final Color $name = ${color(col)}".toString()
            } + positions.collect { String name, List<Vec> ps ->
                "private static final List<Vec> $name = [${ps.collect { Vec p -> literals.point(p) }.join(', ')}]".toString()
            } + profiles.collect { String expression, String name -> "private static final Outline $name = $expression".toString() }
            constants.each { String l -> c.line(l) }
            if (constants) c.line('')
            body.readLines().each { String l -> c.line(l) }
            // a method each, the static initializer of a class being at most 64 KB
            if (!splinesApart) splineMethods(c, splines, 'private ')
            if (pointHelper) {
                c.line('')
                c.line('/** The point (u, v) of the plane */')
                c.block('private static Vec pt(Frame plane, double u, double v)') {
                    c.line('plane.at(new Vec2d(u, v))')
                }
            }
        }
        String main = """\
            /*
             * Displays ${model.fileName} converted, or writes it to the file given (.step, .stl, .png...)
             */
            if (args) ${className}.${entry}().display(args[0])
            else ${className}.${entry}().display()
            """.stripIndent()
        Map<String, String> companions = new LinkedHashMap<>()
        if (splinesApart) {
            splines.groupBy { String expression, String call -> call.substring(0, call.indexOf('.')) }.each { String holder, Map<String, String> held ->
                Code h = new Code()
                h.line("/** B-splines of $className */")
                h.line('@CompileStatic')
                h.block("class $holder") {
                    splineMethods(h, held.collectEntries { String e, String call -> [(e): call.substring(call.indexOf('.') + 1)] } as Map<String, String>, '')
                }
                companions[holder] = imports(h.toString()) + h.toString()
            }
        }
        faceClasses.each { String holder, String source -> companions[holder] = imports(source) + source }
        new Conversion(className, imports(c.toString()) + c.toString(), main, companions)
    }

    private static void splineMethods(Code c, Map<String, String> splines, String visibility) {
        splines.each { String expression, String call ->
            c.line('')
            c.block("${visibility}static ${call.startsWith('surface') ? 'BSplineSurface' : 'BSplineCurve'} $call") {
                c.line(expression)
            }
        }
    }

    // The call giving the B-spline of the expression: a method of the class, or of a class apart when they are many
    private String splineCall(String expression, String kind) {
        String known = splines[expression]
        if (known) return known
        splinesSize += expression.length()
        String holder = ''
        if (splinesApart) {
            if (splineClassSize > 0 && splineClassSize + expression.length() > SPLINES_PER_CLASS) {
                splineClass++
                splineClassSize = 0
            }
            splineClassSize += expression.length()
            holder = "${className}Splines${splineClass}."
        }
        String call = holder + unique(kind + (splines.size() + 1)) + '()'
        splines[expression] = call
        call
    }

    // The imports of the classes the code names
    private static String imports(String code) {
        Code c = new Code()
        c.line('import groovy.transform.CompileStatic')
        Closure<Boolean> names = { String n -> (code =~ /\b$n\b/).find() }
        ['CadDsl', 'CadDslAssembly', 'CadDslPart', 'CadDslShell', 'CadDslSolid', 'Color'].findAll(names).each { String n -> c.line("import org.taack.cad.dsl.$n") }
        ['BSplineCurve', 'BSplineSurface', 'Frame', 'Outline', 'Vec', 'Vec2d'].findAll(names).each { String n -> c.line("import org.taack.cad.dsl.geom.$n") }
        c.line('')
        if (code.contains('assembly(')) c.line('import static org.taack.cad.dsl.CadDsl.assembly')
        c.line('import static org.taack.cad.dsl.CadDsl.cd')
        c.line('')
        c.toString()
    }

    // The products and their solids, each one once
    private void collect(Product p, Set<Long> seen) {
        if (!seen.add(p.id)) return
        p.solids.eachWithIndex { Solid s, int i ->
            if (methods.containsKey(s)) return
            String m = identifier(p.solids.size() > 1 ? "${p.name} ${i + 1}" : p.name, false)
            String n = m
            for (int k = 2; !names.add(n); k++) n = m + k
            methods[s] = n
            owners[s] = p
        }
        p.components.each { Usage u -> collect(u.product, seen) }
    }

    private boolean isSinglePart() {
        model.roots.size() == 1 && !model.roots[0].assembly && model.roots[0].solids.size() == 1
    }

    private String rootName() {
        model.roots.size() == 1 ? model.roots[0].name : model.fileName.replaceFirst(/\.[^.]*$/, '')
    }

    private String writeBody() {
        if (singlePart) {
            Solid s = model.roots[0].solids[0]
            solidMethod(s, true)
        } else {
            assemblyMethod()
            methods.keySet().each { Solid s ->
                Congruence c = derived[s]
                if (c == null) solidMethod(s, false)
                else if (!c.rigid) derivedMethod(s, c)
            }
        }
        out.toString()
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Assembly
    // ---------------------------------------------------------------------------------------------------------------

    private void assemblyMethod() {
        String name = rootName()
        out.line('/**')
        out.line(" * $name, as an assembly of its parts")
        out.line(' */')
        out.block("static CadDslAssembly ${assemblyMethod}()") {
            out.block("assembly(${string(name)})") {
                Map<Solid, String> parts = new LinkedHashMap<>()
                methods.each { Solid s, String m ->
                    String variable = m + 'Part'
                    parts[s] = variable
                    Color col = model.color(s)
                    String colorArg = col ? ", ${colorName(col, m)}" : ''
                    // a part only moved from another one is built by its method
                    Congruence c = derived[s]
                    String method = c != null && c.rigid ? methods[c.base] : m
                    out.line("CadDslPart $variable = part(${method}(), ${string(owners[s].name)}$colorArg)")
                }
                Map<Long, String> assemblies = [:]
                List<Product> roots = model.roots
                if (roots.size() == 1 && roots[0].assembly) {
                    subAssemblies(roots[0], parts, assemblies)
                    placements(roots[0], parts, assemblies)
                } else {
                    roots.each { Product r -> subAssemblies(r, parts, assemblies) }
                    roots.each { Product r -> place(r, Trsf.IDENTITY, parts, assemblies) }
                }
            }
        }
    }

    // The sub-assemblies of p, each one declared once, before the ones using it
    private void subAssemblies(Product p, Map<Solid, String> parts, Map<Long, String> assemblies) {
        for (Usage u in p.components) {
            Product c = u.product
            if (!c.assembly || assemblies.containsKey(c.id)) continue
            subAssemblies(c, parts, assemblies)
            String variable = unique(identifier(c.name, false) + 'Assembly')
            out.block("CadDslAssembly $variable = assembly(${string(c.name)})") {
                placements(c, parts, assemblies)
            }
            assemblies[c.id] = variable
        }
    }

    private void placements(Product p, Map<Solid, String> parts, Map<Long, String> assemblies) {
        p.solids.each { Solid s -> placeSolid(s, Trsf.IDENTITY, parts) }
        p.components.each { Usage u -> place(u.product, u.location, parts, assemblies) }
    }

    private void place(Product p, Trsf location, Map<Solid, String> parts, Map<Long, String> assemblies) {
        List<String> moves = moves(location)
        String suffix = moves ? " { ${moves.join('; ')} }" : ''
        if (p.assembly) {
            out.line("place(${assemblies[p.id]})$suffix")
        } else {
            p.solids.each { Solid s -> placeSolid(s, location, parts) }
        }
    }

    // A solid placed, moved from its base when it is only moved from it
    private void placeSolid(Solid s, Trsf location, Map<Solid, String> parts) {
        Congruence c = derived[s]
        List<String> moves = moves(c != null && c.rigid ? location * c.move : location)
        out.line("place(${parts[s]})${moves ? " { ${moves.join('; ')} }" : ''}")
    }

    /**
     * The method of a solid mirrored or scaled from another one: the solid of its base, mirrored through the plane
     * YZ, scaled, then moved
     */
    private void derivedMethod(Solid s, Congruence c) {
        String m = methods[s]
        out.line('')
        out.line('/**')
        out.line(" * ${owners[s].name}: ${methods[c.base]}${c.mirrored ? ' mirrored' : ''}${c.mirrored && c.scaled ? ' and' : ''}${c.scaled ? ' scaled' : ''}")
        out.line(' */')
        out.block("private static CadDslSolid ${m}()") {
            List<String> calls = ["${methods[c.base]}()".toString()]
            if (c.mirrored) calls << 'mirror(new Vec(), Vec.vX, false)'
            if (c.scaled) calls << "scale(${literals.num(c.scale, Role.LENGTH)})".toString()
            Move move = move(c.move)
            if (move.axis != null) calls << "rotate(new Vec(), ${literals.direction(move.axis)}, ${literals.num(move.degrees, Role.ANGLE)})".toString()
            if (move.translation != null) calls << "translate(${literals.point(move.translation)})".toString()
            out.line(calls.join('.'))
        }
    }

    // rotate() then translate(), as CadDslPlacement applies them
    private List<String> moves(Trsf t) {
        Move move = move(t)
        List<String> moves = []
        if (move.axis != null) moves << "rotate(${literals.direction(move.axis)}, ${literals.num(move.degrees, Role.ANGLE)})".toString()
        if (move.translation != null) {
            Vec v = move.translation
            moves << "translate(${[v.x, v.y, v.z].collect { double x -> literals.num(x, Role.COORDINATE) }.join(', ')})".toString()
        }
        moves
    }

    /** A rotation around an axis through the origin, then a translation, null when there is none */
    @CompileStatic
    private static record Move(Vec axis, double degrees, Vec translation) {}

    private static Move move(Trsf t) {
        double[] m = t.values()
        Vec rotationAxis = null
        double degrees = 0
        double trace = m[0] + m[5] + m[10]
        double angle = acos(max(-1d, min(1d, (trace - 1) / 2)))
        if (angle > 1e-9) {
            Vec axis
            if (PI - angle < 1e-6) {
                // half a turn: the axis is the column of R + I of largest norm
                List<Vec> columns = [new Vec(m[0] + 1, m[4], m[8]), new Vec(m[1], m[5] + 1, m[9]), new Vec(m[2], m[6], m[10] + 1)]
                axis = Geometry.unit(columns.max { Vec c -> Geometry.norm(c) })
            } else {
                axis = Geometry.unit(new Vec(m[9] - m[6], m[2] - m[8], m[4] - m[1]))
            }
            rotationAxis = axis
            degrees = toDegrees(angle)
        }
        Vec translation = new Vec(m[3], m[7], m[11])
        new Move(rotationAxis, degrees, Geometry.norm(translation) > 1e-9 ? translation : null)
    }

    private String colorName(Color c, String part) {
        colors.computeIfAbsent(c) { unique(constant(part) + '_COLOR') }
    }

    private static String color(Color c) {
        Map<String, Color> known = [BLACK: Color.BLACK, WHITE: Color.WHITE, GRAY: Color.GRAY, RED: Color.RED, GREEN: Color.GREEN,
                                    BLUE: Color.BLUE, YELLOW: Color.YELLOW, CYAN: Color.CYAN, MAGENTA: Color.MAGENTA, ORANGE: Color.ORANGE]
        int r = (int) round(c.r * 255), g = (int) round(c.g * 255), b = (int) round(c.b * 255)
        String name = known.find { String n, Color k -> round(k.r * 255) == r && round(k.g * 255) == g && round(k.b * 255) == b }?.key
        name ? "Color.$name" : "Color.rgb($r, $g, $b)"
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Solids
    // ---------------------------------------------------------------------------------------------------------------

    private void solidMethod(Solid s, boolean single) {
        String m = methods[s]
        if (out.toString()) out.line('')
        out.line('/**')
        out.line(" * ${owners[s].name}${plans[s].notes ? ', not exact: ' + plans[s].notes.join('; ') : ''}")
        out.line(' */')
        out.block("${single ? '' : 'private '}static CadDslSolid ${m}()") {
            out.line('CadDsl s = cd()')
            direction = Vec.vZ
            ops(plans[s].ops, m)
            faceColors(s)
            out.line('s')
        }
    }

    /**
     * The colors of the faces not of the color of the part, given at a point inside each one; the faces whose normal is
     * not known (B-spline surfaces) keep the color of the part
     */
    private void faceColors(Solid solid) {
        Color part = model.color(solid)
        Map<String, List<Vec>> points = new LinkedHashMap<>()
        Map<String, Color> byKey = [:]
        for (Face f in solid.faces) {
            Color c = model.faceColor(f)
            if (c == null || part != null && color(c) == color(part)) continue
            Vec p = f.inside
            if (p == null) continue
            points.computeIfAbsent(color(c)) { [] } << p
            byKey[color(c)] = c
        }
        points.each { String key, List<Vec> ps ->
            // a color of its own name written so, the others as constants
            String c = color(byKey[key])
            out.line("s.color(${c.startsWith('Color.rgb') ? colorName(byKey[key], methods[solid] + 'Face') : c},")
            out.indent {
                out.indent {
                    ps.eachWithIndex { Vec p, int i ->
                        out.line("new Vec(${[p.x, p.y, p.z].collect { double v -> literals.num(v, Role.COORDINATE) }.join(', ')})${i < ps.size() - 1 ? ',' : ')'}")
                    }
                }
            }
        }
    }

    private void ops(List<Op> ops, String part) {
        first(ops[0].shape())
        List<Op> rest = ops.drop(1)
        int i = 0
        while (i < rest.size()) {
            Op op = rest[i]
            if (op.shape() instanceof FilletShape) {
                fillet((FilletShape) op.shape())
                i++
                continue
            }
            // the shapes cut, or fused, one after the other go in the same closure, but for the single prisms
            List<Op> run = [op]
            while (i + run.size() < rest.size() && rest[i + run.size()].cut() == op.cut() && !(rest[i + run.size()].shape() instanceof FilletShape)) {
                run << rest[i + run.size()]
            }
            i += run.size()
            List<Shape> shapes = run.collect { Op o -> anchored(o.shape()) }
            // the same shape turned around an axis, again and again
            Map<String, List<Shape>> byShape = new LinkedHashMap<>()
            shapes.each { Shape sh -> byShape.computeIfAbsent(sh.shapeKey()) { [] } << sh }
            List<Circular> circulars = byShape.values().findResults { List<Shape> same -> Circular.find(same) } as List<Circular>
            Set<Shape> turned = Collections.newSetFromMap(new IdentityHashMap<Shape, Boolean>())
            circulars.each { Circular c -> turned.addAll(c.sources) }
            Map<String, List<Shape>> byKey = new LinkedHashMap<>()
            shapes.findAll { Shape sh -> !turned.contains(sh) }.each { Shape sh -> byKey.computeIfAbsent(sh.key()) { [] } << sh }
            List<List<Shape>> inClosure = []
            byKey.values().each { List<Shape> same ->
                if (same.size() == 1 && same[0] instanceof PrismShape) prism((PrismShape) same[0], op.cut(), 's.')
                else inClosure << same
            }
            if (inClosure || circulars) {
                out.block("s.${op.cut() ? 'cut' : 'fuse'}") {
                    circulars.each { Circular c -> circular(c) }
                    inClosure.each { List<Shape> same ->
                        if (same.size() == 1) shape(same[0], '')
                        else pattern(same, part, op.cut())
                    }
                }
            }
        }
    }

    // The edges of the face at an end of the solid rounded
    private void fillet(FilletShape f) {
        Vec n = f.normal
        String axis = Geometry.parallel(n, Vec.vX) ? 'X' : Geometry.parallel(n, Vec.vY) ? 'Y' : 'Z'
        double along = axis == 'X' ? n.x : axis == 'Y' ? n.y : n.z
        out.line("s.${along > 0 ? 'top' : 'but'}${axis}().fillet(${literals.num(f.radius, Role.RADIUS)})")
    }

    // The shape creating the solid
    private void first(Shape s) {
        if (s instanceof PrismShape) prism((PrismShape) s, false, 's.')
        else shape(s, 's.')
    }

    // Prisms and revolutions are compared from the start of their profile, the other shapes from their anchor
    private static Shape anchored(Shape s) {
        s instanceof PrismShape ? new PrismShape(((PrismShape) s).profile.anchoredAtStart(), ((PrismShape) s).vector) : s
    }

    /** The same shape turned around an axis: the first one, then copies, each one the one before turned */
    private void circular(Circular c) {
        shape(c.shapes[0], '')
        out.line("for (int i = 1; i < ${c.shapes.size()}; i++) rotate(${literals.point(c.center)}, ${literals.direction(c.axis)}, ${literals.num(c.degrees, Role.ANGLE)}, true)")
    }

    /** The same shape at several positions, in a loop */
    private void pattern(List<Shape> same, String part, boolean cut) {
        String name = unique(constant(part) + (cut ? '_HOLES' : '_BOSSES'))
        positions[name] = same.collect { Shape s -> s.anchor }
        out.block("for (Vec p : $name)") {
            shape(same[0], '', 'p')
        }
    }

    /**
     * The statements of a shape
     * @param receiver 's.' or '' in a closure
     * @param at The expression of its anchor in a loop, null to write it
     */
    private void shape(Shape s, String receiver, String at = null) {
        if (s instanceof PrismShape) {
            prism((PrismShape) s, false, receiver, at)
        } else if (s instanceof RevolutionShape) {
            RevolutionShape r = (RevolutionShape) s
            // the profile in (radius, height) from the anchor, on the axis
            String anchor = at ?: literals.point(r.anchor)
            String profile = profile(r.profile, receiver, anchor)
            out.line("${profile}.revolution($anchor, ${literals.direction(r.axis)})")
        } else if (s instanceof BoxShape) {
            BoxShape b = (BoxShape) s
            primitive(receiver, at ?: literals.point(b.anchor), Vec.vZ,
                    "box(${literals.num(b.size.x, Role.LENGTH)}, ${literals.num(b.size.y, Role.LENGTH)}, ${literals.num(b.size.z, Role.LENGTH)})")
        } else if (s instanceof ConeShape) {
            ConeShape c = (ConeShape) s
            String h = literals.num(c.height, Role.LENGTH)
            primitive(receiver, at ?: literals.point(c.anchor), c.direction, c.cylinder ?
                    "cylinder(${literals.num(c.r1, Role.RADIUS)}, $h)" :
                    "cone(${literals.num(c.r1, Role.RADIUS)}, ${literals.num(c.r2, Role.RADIUS)}, $h)")
        } else if (s instanceof ShellShape) {
            shell(((ShellShape) s).solid, receiver)
        } else if (s instanceof SphereShape) {
            SphereShape sp = (SphereShape) s
            primitive(receiver, at ?: literals.point(sp.anchor), direction, "sphere(${literals.num(sp.radius, Role.RADIUS)})")
        }
    }

    /** The faces of the solid as in the STEP file, sewn */
    private void shell(Solid solid, String receiver) {
        if (solid.faces.size() <= FACES_PER_CLASS) {
            declare(solid.faces)
            out.block("${receiver}shell") {
                solid.faces.each { Face f -> face(f, '') }
            }
            return
        }
        // many faces: a class for each group of them, its method small enough and its constants few enough
        out.block("${receiver}shell") {
            solid.faces.collate(FACES_PER_CLASS).each { List<Face> group ->
                String holder = "${className}Faces${faceClasses.size() + 1}"
                Code main = out
                out = new Code()
                out.line("/** Faces of $className */")
                out.line('@CompileStatic')
                out.block("class $holder") {
                    out.block('static void faces(CadDslShell s)') {
                        declare(group)
                        group.each { Face f -> face(f, 's.') }
                    }
                }
                faceClasses[holder] = out.toString()
                out = main
                out.line("${holder}.faces(delegate as CadDslShell)")
            }
        }
    }

    // The statements of a face of a shell
    private void face(Face f, String receiver) {
                String sense = f.sameSense ? '' : ', false'
                Surface sf = f.surface
                String face
                if (sf instanceof PlaneSurface) {
                    face = "planeFace(${frame(sf.frame)}$sense)"
                } else if (sf instanceof ConeSurface) {
                    ConeSurface c = (ConeSurface) sf
                    face = c.cylinder ? "cylindricalFace(${frame(c.frame)}, ${radius(c.radius)}$sense)" :
                            "conicalFace(${frame(c.frame)}, ${radius(c.radius)}, ${exact(toDegrees(c.semiAngle))}$sense)"
                } else if (sf instanceof SphereSurface) {
                    face = "sphericalFace(${frame(sf.frame)}, ${radius(((SphereSurface) sf).radius)}$sense)"
                } else if (sf instanceof TorusSurface) {
                    TorusSurface t = (TorusSurface) sf
                    face = "toroidalFace(${frame(t.frame)}, ${radius(t.major)}, ${radius(t.minor)}$sense)"
                } else if (sf instanceof ExtrusionSurface) {
                    face = "bsplineFace(${spline(((ExtrusionSurface) sf).spline(f.points))}$sense)"
                } else {
                    face = "bsplineFace(${spline((SplineSurface) sf)}$sense)"
                }
                List<Loop> loops = f.loops.findAll { Loop l -> l.coedges }
                if (!loops) {
                    out.line("$receiver$face {}")
                    return
                }
                out.block(receiver + face) {
                    loops.each { Loop l ->
                        out.block("loop(${point(l.coedges[0].start)})") {
                            l.coedges.each { Coedge c -> out.line(edge(c)) }
                        }
                    }
                }
    }

    // The statement of the edge of a loop
    private String edge(Coedge c) {
        String to = point(c.end)
        String reversed = c.forward == c.edge.sameSense ? '' : ', true'
        Curve curve = c.edge.curve
        if (curve instanceof LineCurve) return "line($to)"
        if (curve instanceof ConicCurve) {
            ConicCurve k = (ConicCurve) curve
            if (abs(k.r1 - k.r2) < 1e-12) return "circle(${frame(k.frame)}, ${radius(k.r1)}, $to$reversed)"
            return "ellipse(${frame(k.frame)}, ${radius(k.r1)}, ${radius(k.r2)}, $to$reversed)"
        }
        "bspline(${spline((SplineCurve) curve)}, $to$reversed)"
    }

    /**
     * Declares the points and the frames used more than once by faces, as variables: those of the vertices, of the
     * centers and of the axes
     */
    private void declare(Collection<Face> faces) {
        shellNames = [:]
        List<Vec> points = []
        List<Frame> frames = []
        List<Double> radii = []
        for (Face f in faces) {
            Frame sf = surfaceFrame(f.surface)
            if (sf != null) frames << sf
            radii.addAll(surfaceRadii(f.surface))
            for (Loop l in f.loops) {
                if (l.coedges) points << l.coedges[0].start
                for (Coedge c in l.coedges) {
                    points << c.end
                    if (c.edge.curve instanceof ConicCurve) {
                        ConicCurve k = (ConicCurve) c.edge.curve
                        frames << k.frame
                        radii << k.r1
                        if (abs(k.r1 - k.r2) >= 1e-12) radii << k.r2
                    }
                }
            }
        }
        points.addAll(frames*.origin)
        name(points.collect { Vec p -> exactPoint(p) }, 'p', 'Vec')
        name(frames.collect { Frame f -> frame(f) }, 'f', 'Frame')
        name(radii.collect { Double r -> exact(r) }, 'r', 'double')
    }

    private static List<Double> surfaceRadii(Surface s) {
        if (s instanceof ConeSurface) return [((ConeSurface) s).radius]
        if (s instanceof SphereSurface) return [((SphereSurface) s).radius]
        if (s instanceof TorusSurface) return [((TorusSurface) s).major, ((TorusSurface) s).minor]
        []
    }

    // A radius of a shell: its variable, else its value
    private String radius(double r) {
        String e = exact(r)
        shellNames[e] ?: e
    }

    // Declares as variables the expressions found more than once, named after the prefix in their order
    private void name(List<String> expressions, String prefix, String type) {
        Map<String, Integer> uses = [:]
        expressions.each { String e -> uses[e] = (uses[e] ?: 0) + 1 }
        int i = 0
        uses.each { String e, Integer n ->
            if (n < 2) return
            String variable = "$prefix${++i}"
            out.line("$type $variable = $e")
            shellNames[e] = variable
        }
    }

    private static Frame surfaceFrame(Surface s) {
        if (s instanceof PlaneSurface) return ((PlaneSurface) s).frame
        if (s instanceof ConeSurface) return ((ConeSurface) s).frame
        if (s instanceof SphereSurface) return ((SphereSurface) s).frame
        if (s instanceof TorusSurface) return ((TorusSurface) s).frame
        null
    }

    // A point of a shell: its variable, else its coordinates
    private String point(Vec p) {
        String e = exactPoint(p)
        shellNames[e] ?: e
    }

    /**
     * A frame of a shell: its variable, else written out, with the variable of its origin. The x of the frame is left
     * out when it is the one Frame takes by default
     */
    private String frame(Frame f) {
        String e = "new Frame(${point(f.origin)}, ${exactDirection(f.z)}"
        Frame implicit = new Frame(f.origin, f.z)
        if (!Geometry.same(implicit.x, f.x, 1e-12)) e += ", ${exactDirection(f.x)}"
        e += ')'
        shellNames[e] ?: e
    }

    private static String exactDirection(Vec d) {
        for (Vec a in [Vec.vX, Vec.vY, Vec.vZ]) {
            String name = 'Vec.v' + (a.is(Vec.vX) ? 'X' : a.is(Vec.vY) ? 'Y' : 'Z')
            if (Geometry.same(d, a, 1e-12)) return name
            if (Geometry.same(d, -a, 1e-12)) return '-' + name
        }
        exactPoint(d)
    }

    // The method giving a B-spline curve
    private String spline(SplineCurve c) {
        List<String> args = ["${c.degree}".toString(), "[${c.poles.collect { Vec p -> exactPoint(p) }.join(', ')}]".toString(),
                             c.multiplicities.toString(), "[${c.distinctKnots.collect { Double k -> exact(k) }.join(', ')}]".toString()]
        if (c.weights) args << "[${c.weights.collect { double w -> exact(w) }.join(', ')}]".toString()
        splineCall("new BSplineCurve(${args.join(', ')})".toString(), 'curve')
    }

    // The method giving a B-spline surface, its poles a row a line
    private String spline(SplineSurface s) {
        String rows = s.poles.collect { List<Vec> row -> "[${row.collect { Vec p -> exactPoint(p) }.join(', ')}]" }.join(',\n            ')
        List<String> args = ["${s.uDegree}".toString(), "${s.vDegree}".toString(), "[\n            $rows]".toString(),
                             Geometry.grouped(s.uKnots)*.size().toString(), Geometry.grouped(s.vKnots)*.size().toString(),
                             "[${Geometry.grouped(s.uKnots).collect { List<Double> g -> exact(g[0]) }.join(', ')}]".toString(),
                             "[${Geometry.grouped(s.vKnots).collect { List<Double> g -> exact(g[0]) }.join(', ')}]".toString()]
        if (s.weights) args << "[${s.weights.collect { List<Double> row -> "[${row.collect { Double w -> exact(w) }.join(', ')}]" }.join(', ')}]".toString()
        splineCall("new BSplineSurface(${args.join(', ')})".toString(), 'surface')
    }

    // A number of a shell, as precise as the STEP file
    private static String exact(double v) {
        BigDecimal d = BigDecimal.valueOf(v).setScale(10, java.math.RoundingMode.HALF_EVEN).stripTrailingZeros()
        (d.signum() == 0 ? '0' : d.toPlainString()) + 'd'
    }

    private static String exactPoint(Vec p) {
        "new Vec(${exact(p.x)}, ${exact(p.y)}, ${exact(p.z)})"
    }

    private void primitive(String receiver, String at, Vec d, String statement) {
        List<String> lines = []
        if (!Geometry.same(d, direction, 1e-12)) {
            lines << "direction(${literals.direction(d)})".toString()
            direction = d
        }
        lines << statement
        if (at == 'new Vec()') {
            lines.each { String l -> out.line(receiver + l) }
        } else {
            out.block("${receiver}position($at)") {
                lines.each { String l -> out.line(l) }
            }
        }
    }

    private void prism(PrismShape p, boolean cut, String receiver, String at = null) {
        String profile = profile(p.profile, receiver, at)
        String length = literals.num(Geometry.norm(p.vector), Role.LENGTH)
        // along the normal of the frame of the profile, its length; else along the vector
        String along = Geometry.same(Geometry.unit(p.vector), p.profile.normal, 1e-9) ? length :
                Geometry.same(Geometry.unit(p.vector), -p.profile.normal, 1e-9) ? "-$length" : literals.point(p.vector)
        out.line("${profile}.${cut ? 'hole' : 'prism'}($along)")
    }

    /**
     * The face of a profile: face(frame, outlines) when its loops are outlines, else its wires
     * @param at The anchor of the profile in a loop
     */
    private String profile(Profile p, String receiver, String at) {
        Plane frame = frame(p, at)
        Vec2d offset = frame.offset()
        List<List<String>> outlines = p.loops.collect { Loop2d l -> outline(l, offset) }
        if (outlines.every()) {
            List<String> named = outlines.collect { List<String> o ->
                String expression = o.join('')
                // in a loop, a constant; else inline when short, a variable when long
                if (at != null && at.matches(/[a-z]\w*/)) return profiles.computeIfAbsent(expression) { unique('PROFILE_' + (profiles.size() + 1)) }
                if (expression.length() <= 60) return expression
                String variable = unique('outline')
                out.line("Outline $variable = ${o[0]}")
                out.indent { out.indent { o.drop(1).each { String e -> out.line(e) } } }
                variable
            }
            return "${receiver}face(${frame.expression()}, ${named.join(', ')})"
        }
        pointHelper = true
        String plane = unique('plane')
        out.line("Frame $plane = ${frame.expression()}")
        List<String> lines = []
        p.loops.eachWithIndex { Loop2d l, int i ->
            if (l.segs.any { Seg s -> s.spline != null } || l.segs.size() > SVG_SEGMENTS) {
                // the path of an SVG drawing, its y down, from the bottom left corner of its bounding box
                String path = svgPath(l, offset)
                double[] b = bounds(path)
                out.line("${i == 0 ? receiver + 'wireFrom' : '}.move'}(${pt(plane, new Vec2d(b[0], -b[3]))}) {")
                out.indent {
                    out.line("svg(${string(path)}, ${exact(b[2] - b[0])}, direction: ${plane}.x, normal: ${plane}.z)")
                }
                return
            }
            Vec2d start = l.segs[0].from + offset
            out.line("${i == 0 ? receiver + 'wireFrom' : '}.move'}(${pt(plane, start)}) {")
            out.indent {
                l.segs.each { Seg s ->
                    if (s.line) out.line("edge(${pt(plane, s.to + offset)})")
                    else if (s.from.distance(s.to) < 1e-9) {
                        // a whole circle: two half circles
                        Vec2d c = s.center + offset, r = s.from + offset - c
                        Vec2d q = new Vec2d(-r.y, r.x) * (s.ccw ? 1 : -1)
                        out.line("arc(${pt(plane, c - r)}, ${pt(plane, c + q)})")
                        out.line("arc(${pt(plane, c + r)}, ${pt(plane, c - q)})")
                    } else out.line("arc(${pt(plane, s.to + offset)}, ${pt(plane, s.middle + offset)})")
                }
            }
        }
        '}.toFace()'
    }

    /**
     * The loop as the data of an SVG path, its y down: lines, arcs, and the Bezier curves of its B-splines
     */
    private static String svgPath(Loop2d l, Vec2d offset) {
        StringBuilder b = new StringBuilder("M ${xy(l.segs[0].from + offset)}")
        for (Seg s in l.segs) {
            if (s.spline != null) {
                for (List<Vec> piece in s.spline.beziers) {
                    String command = piece.size() == 2 ? 'L' : piece.size() == 3 ? 'Q' : 'C'
                    b << " $command " << piece.drop(1).collect { Vec p -> xy(new Vec2d(p.x, p.y) + offset) }.join(' ')
                }
            } else if (s.arc) {
                // the y down turns a counterclockwise arc clockwise
                String r = "${Shapes.num(s.radius)} ${Shapes.num(s.radius)} 0"
                int sweep = s.ccw ? 0 : 1
                if (s.from.distance(s.to) < 1e-9) {
                    Vec2d opposite = s.center * 2 - s.from
                    b << " A $r 0 $sweep ${xy(opposite + offset)} A $r 0 $sweep ${xy(s.to + offset)}"
                } else b << " A $r ${s.sweep > PI ? 1 : 0} $sweep ${xy(s.to + offset)}"
            } else b << " L ${xy(s.to + offset)}"
        }
        b << ' Z'
        b.toString()
    }

    private static String xy(Vec2d p) { "${Shapes.num(p.x)} ${Shapes.num(-p.y)}" }

    // The bounding box of a path, as the DSL finds it: [xMin, yMin, xMax, yMax]
    private static double[] bounds(String path) {
        double[] b = null
        for (SvgContour c in SvgReader.read(path)) {
            double[] cb = c.bounds()
            b = b == null ? cb : [min(b[0], cb[0]), min(b[1], cb[1]), max(b[2], cb[2]), max(b[3], cb[3])] as double[]
        }
        b
    }

    private String pt(String plane, Vec2d p) {
        "pt($plane, ${literals.num(p.x, Role.COORDINATE)}, ${literals.num(p.y, Role.COORDINATE)})"
    }

    /**
     * The frame of the profile: Frame.xy, xz or yz for the principal planes, the profile moved by the anchor in it
     */
    private Plane frame(Profile p, String at) {
        Vec n = p.normal, x = p.x, a = p.anchor
        if (at == null || at == 'new Vec()') {
            if (same(n, Vec.vZ) && same(x, Vec.vX)) return new Plane("Frame.xy(${literals.num(a.z, Role.COORDINATE)})", new Vec2d(a.x, a.y))
            if (same(n, -Vec.vY) && same(x, Vec.vX)) return new Plane("Frame.xz(${literals.num(a.y, Role.COORDINATE)})", new Vec2d(a.x, a.z))
            if (same(n, Vec.vX) && same(x, Vec.vY)) return new Plane("Frame.yz(${literals.num(a.x, Role.COORDINATE)})", new Vec2d(a.y, a.z))
        }
        new Plane("new Frame(${at ?: literals.point(a)}, ${literals.direction(n)}, ${literals.direction(x)})", new Vec2d())
    }

    /** The expression of a frame, and where the anchor of a profile is in it */
    @CompileStatic
    private static record Plane(String expression, Vec2d offset) {}

    private static boolean same(Vec a, Vec b) { Geometry.same(a, b, 1e-9) }

    /**
     * The loop as an Outline, moved by offset: a circle, or lines with fillets between them; null when it is not one
     * @return new Outline(), then its elements
     */
    private List<String> outline(Loop2d l, Vec2d offset) {
        if (l.circle) {
            Seg s = l.segs[0]
            Vec2d c = s.center + offset
            return ['new Outline()', ".circle(${literals.num(c.x, Role.COORDINATE)}, ${literals.num(c.y, Role.COORDINATE)}, ${literals.num(s.radius, Role.RADIUS)})".toString()]
        }
        List<Seg> segs = l.segs
        int n = segs.size()
        if (n < 3 || segs.any { Seg s -> s.spline != null }) return null
        // its numbers are counted only when it is one
        for (int i = 0; i < n; i++) {
            Seg s = segs[i], before = segs[(i - 1 + n) % n], after = segs[(i + 1) % n]
            if (s.arc && (before.arc || after.arc || !tangent(before, s.from, s) || !tangent(after, s.to, s))) return null
        }
        List<String> b = ['new Outline()']
        for (int i = 0; i < n; i++) {
            Seg s = segs[i]
            if (s.line) {
                Vec2d p = s.from + offset, d = s.to - s.from
                b << ".line(${literals.num(p.x, Role.COORDINATE)}, ${literals.num(p.y, Role.COORDINATE)}, ${literals.num(d.x, Role.LENGTH)}, ${literals.num(d.y, Role.LENGTH)})".toString()
                continue
            }
            b << ".fillet(${literals.num(s.ccw ? s.radius : -s.radius, Role.RADIUS)})".toString()
        }
        b
    }

    // Whether the line touches the arc tangentially at p
    private static boolean tangent(Seg line, Vec2d p, Seg arc) {
        Vec2d d = line.to - line.from, r = p - arc.center
        double dn = d.distance(new Vec2d()), rn = r.distance(new Vec2d())
        abs(d.x * r.x + d.y * r.y) < 1e-6 * dn * rn
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Names
    // ---------------------------------------------------------------------------------------------------------------

    /** The name as a Java identifier: camelCase, PascalCase for a class */
    static String identifier(String name, boolean type) {
        List<String> words = (name ?: 'part').split(/[^A-Za-z0-9]+/).findAll() as List<String>
        if (!words) words = ['part']
        String id = words.withIndex().collect { String w, int i ->
            String lower = w == w.toUpperCase() && w.length() > 1 ? w.toLowerCase() : w
            i == 0 && !type ? lower[0].toLowerCase() + lower.substring(1) : lower[0].toUpperCase() + lower.substring(1)
        }.join('')
        if (Character.isDigit(id.charAt(0))) id = (type ? 'Part' : 'part') + id
        !type && id in RESERVED ? id + 'Part' : id
    }

    private static String constant(String method) {
        method.replaceAll(/([a-z0-9])([A-Z])/, '$1_$2').toUpperCase()
    }

    // The names given on each pass, in the same order: the same names on each one
    private String unique(String name) {
        String n = name
        int i = 2
        while (names.contains(n) || !local.add(n)) n = name + i++
        n
    }

    private static String string(String s) {
        "'" + s.replace('\\', '\\\\').replace("'", "\\'") + "'"
    }
}
