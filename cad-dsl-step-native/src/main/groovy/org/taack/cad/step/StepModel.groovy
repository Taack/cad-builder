package org.taack.cad.step

import groovy.transform.CompileStatic
import org.taack.cad.dsl.Color
import org.taack.cad.dsl.geom.Frame
import org.taack.cad.dsl.geom.Trsf
import org.taack.cad.step.brep.BrepReader
import org.taack.cad.step.brep.Face
import org.taack.cad.step.brep.Solid
import org.taack.cad.step.part21.Entity
import org.taack.cad.step.part21.StepData

import static org.taack.cad.step.part21.StepData.number
import static org.taack.cad.step.part21.StepData.text

/**
 * The products of a STEP file: parts, with their solids and colors, and assemblies, placing their components
 */
@CompileStatic
final class StepModel {
    /**
     * A product: a part when it has solids, an assembly when it has components; both when an assembly has solids of its
     * own
     */
    @CompileStatic
    static final class Product {
        final long id
        final String name
        final List<Solid> solids = []
        final List<Usage> components = []

        Product(long id, String name) {
            this.id = id
            this.name = name
        }

        boolean isAssembly() { !components.empty }

        @Override
        String toString() { "Product#$id($name)" }
    }

    /** A component of an assembly: a product, placed by a move from its coordinates to the ones of the assembly */
    @CompileStatic
    static record Usage(Product product, Trsf location) {}

    final String fileName
    final List<Product> roots
    // colors of the solids, and of their faces, by entity id
    private final Map<Long, Color> colors

    private StepModel(String fileName, List<Product> roots, Map<Long, Color> colors) {
        this.fileName = fileName
        this.roots = roots
        this.colors = colors
    }

    /** The color of the solid, else the one of more than half of its faces, null when it has none */
    Color color(Solid solid) {
        if (colors[solid.id]) return colors[solid.id]
        Map.Entry<Color, Integer> most = solid.faces.findResults { colors[it.id] }.countBy { it }.max { it.value }
        most != null && most.value * 2 > solid.faces.size() ? most.key : null
    }

    /** The color of the face itself, null when it has none */
    Color faceColor(Face face) { colors[face.id] }

    static StepModel read(File file) {
        StepData data = StepData.read(file)
        BrepReader breps = new BrepReader(data)
        Map<Long, Product> products = [:]
        for (Entity pd in data.all('PRODUCT_DEFINITION')) {
            Entity product = data.ref(data.ref(pd[2])[2])
            String name = text(product[1]) ?: text(product[0])
            // OCCT names the products it is not given a name for after itself
            if (!name?.trim() || name.startsWith('Open CASCADE STEP translator')) name = file.name.replaceFirst(/\.[^.]*$/, '')
            products[pd.id] = new Product(pd.id, name)
        }
        // the shapes of the products, through their representations
        Map<Long, Set<Long>> representations = [:]
        for (Entity sdr in data.all('SHAPE_DEFINITION_REPRESENTATION')) {
            Product p = products[data.ref(data.ref(sdr[0])[2]).id]
            if (p == null) continue
            Set<Long> reps = representations.computeIfAbsent(p.id) { [] as Set<Long> }
            for (Entity solid in solids(data, data.ref(sdr[1]), reps)) p.solids << breps.solid(solid)
        }
        // the components of the assemblies, and where they are
        Map<Long, Trsf> locations = [:]
        for (Entity cdsr in data.all('CONTEXT_DEPENDENT_SHAPE_REPRESENTATION')) {
            Entity occurrence = data.ref(data.ref(cdsr[1])[2])
            Set<Long> child = occurrence.is('NEXT_ASSEMBLY_USAGE_OCCURRENCE') ? representations[data.ref(occurrence[4]).id] : null
            locations[occurrence.id] = location(data, breps, data.ref(cdsr[0]), child ?: [] as Set<Long>)
        }
        Set<Long> components = [] as Set<Long>
        for (Entity nauo in data.all('NEXT_ASSEMBLY_USAGE_OCCURRENCE')) {
            Product parent = products[data.ref(nauo[3]).id], child = products[data.ref(nauo[4]).id]
            if (parent == null || child == null) continue
            parent.components << new Usage(child, locations[nauo.id] ?: Trsf.IDENTITY)
            components << child.id
        }
        List<Product> roots = products.values().findAll { Product p ->
            !(p.id in components) && (p.assembly || p.solids)
        }.sort { Product p -> p.id }
        new StepModel(file.name, roots, colors(data))
    }

    /**
     * The solids of a representation, and of those it is related to without a move (as the shape representation of a
     * part with the one of its B-rep)
     */
    private static List<Entity> solids(StepData data, Entity rep, Set<Long> seen) {
        if (rep == null || !seen.add(rep.id)) return []
        List<Entity> found = data.refs(rep[1]).findAll { Entity item -> item.isAny(BrepReader.SOLIDS) }
        for (Entity srr in data.all('SHAPE_REPRESENTATION_RELATIONSHIP')) {
            if (srr.complex) continue
            Entity r1 = data.ref(srr[2]), r2 = data.ref(srr[3])
            if (r1?.id == rep.id) found += solids(data, r2, seen)
            else if (r2?.id == rep.id) found += solids(data, r1, seen)
        }
        found
    }

    /**
     * The move from the representation of a component to the one of its assembly: from the frame of the
     * ITEM_DEFINED_TRANSFORMATION in the representation of the component to the one in the assembly. item1 is in rep_1,
     * item2 in rep_2, rep_1 being the component in most files, the assembly in others (as SolidWorks writes them)
     * @param child The representations of the component
     */
    private static Trsf location(StepData data, BrepReader breps, Entity relationship, Set<Long> child) {
        List<Object> withTransformation = relationship.params('REPRESENTATION_RELATIONSHIP_WITH_TRANSFORMATION')
        Entity transformation = withTransformation ? data.ref(withTransformation[0]) : null
        if (transformation == null || !transformation.is('ITEM_DEFINED_TRANSFORMATION')) return Trsf.IDENTITY
        Entity item1 = data.ref(transformation[2]), item2 = data.ref(transformation[3])
        List<Object> reps = relationship.params('REPRESENTATION_RELATIONSHIP')
        Entity rep1 = data.ref(reps[2]), rep2 = data.ref(reps[3])
        if (rep2 != null && rep2.id in child && !(rep1?.id in child)) (item1, item2) = [item2, item1]
        frame(breps.placement(item2)) * frame(breps.placement(item1)).inverse()
    }

    private static Trsf frame(Frame f) {
        Trsf.ofFrame(f.origin, f.x, f.z)
    }

    private static Map<Long, Color> colors(StepData data) {
        Map<Long, Color> colors = [:]
        for (Entity styled in data.all('STYLED_ITEM') + data.all('OVER_RIDING_STYLED_ITEM')) {
            Entity item = data.ref(styled[2])
            Color c = color(data, data.refs(styled[1]), 0)
            if (item != null && c != null) colors[item.id] = c
        }
        colors
    }

    // The first color found under the presentation styles of a styled item
    private static Color color(StepData data, List<Entity> entities, int depth) {
        if (depth > 8) return null
        for (Entity e in entities) {
            if (e.is('COLOUR_RGB')) return new Color(number(e[1]), number(e[2]), number(e[3]))
            if (e.is('DRAUGHTING_PRE_DEFINED_COLOUR')) return predefined(text(e[0]))
            if (e.is('CURVE_STYLE')) continue
            List<Entity> under = e.complex ? [] : e.params.collectMany { Object p -> p instanceof List ? data.refs(p) : [data.ref(p)].findAll() }
            Color c = color(data, under, depth + 1)
            if (c != null) return c
        }
        null
    }

    private static Color predefined(String name) {
        switch (name) {
            case 'black': return Color.BLACK
            case 'red': return Color.RED
            case 'green': return Color.GREEN
            case 'blue': return Color.BLUE
            case 'yellow': return Color.YELLOW
            case 'magenta': return Color.MAGENTA
            case 'cyan': return Color.CYAN
            default: return Color.WHITE
        }
    }
}
