package org.taack.cad.dsl

import groovy.transform.CompileStatic
import org.taack.cad.dsl.geom.Vec

/**
 * A clearance or a creepage distance between two conductors, see {@link Insulation}: its length and its path, maybe
 * by floating conductors, in legs to each of them and from the last one.
 */
@CompileStatic
final class Gap {
    /** The radius of the tube {@link #draw} draws along the path, in mm */
    static final double PATH_RADIUS = 0.05d
    /** The radius of the balls {@link #draw} puts on the ends of the legs, as many times that of the tube */
    static final double POINT_SCALE = 4.0d
    // The bends of the tube are balls a little wider than it, for their surfaces not to meet along its rim
    private static final double BEND_SCALE = 1.2d
    // Points closer than this are one point of the path
    private static final double SAME_POINT = 1.0e-4d

    /** The conductor the path starts from */
    final String from
    /** The conductor it ends on */
    final String to
    /**
     * In mm. With no path, the length the gap is at least: the limit of the search when no path is shorter, infinite
     * when none joins the conductors.
     */
    final double length
    /** From a point of the first conductor to one of the other, through the points where the path bends */
    final List<Vec> path
    // null when the gap is by no floating conductor
    private final List<Gap> legs

    /** A gap straight from one conductor to the other, by no floating conductor */
    Gap(String from, String to, double length, List<Vec> path) {
        this(from, to, length, path, null)
    }

    private Gap(String from, String to, double length, List<Vec> path, List<Gap> legs) {
        this.from = from
        this.to = to
        this.length = length
        this.path = path
        this.legs = legs
    }

    /**
     * @return The gap by floating conductors, legs to the first one, then to the next ones: as long as them added, of
     * their paths one after the other, at least as long when one has no path
     */
    static Gap by(List<Gap> legs) {
        if (legs.size() == 1) return legs.first()
        boolean found = legs.every { Gap g -> g.found }
        double length = 0.0d
        for (Gap g : legs) length += g.length
        new Gap(legs.first().from, legs.last().to, length, found ? legs.collectMany { Gap g -> g.path } : [], legs)
    }

    /**
     * @return Whether the path was found, else the length is a limit the gap is longer than
     */
    boolean isFound() {
        !path.empty
    }

    /**
     * @return The gaps between the conductors one after the other, this one when it is by no floating conductor
     */
    List<Gap> getLegs() {
        legs ?: [this]
    }

    /**
     * @return The floating conductors the path goes by, in order
     */
    List<String> getVia() {
        legs ? legs.init().collect { Gap g -> g.to } : []
    }

    /**
     * @return This gap from the other conductor, its path reversed
     */
    Gap reversed() {
        legs ? by(legs.reverse().collect { Gap g -> g.reversed() }) : new Gap(to, from, length, path.reverse())
    }

    /**
     * Draws the path, to place in an assembly ({@link CadDslAssembly#gap}): a tube along each leg, a ball on its ends,
     * the points of the conductors it joins
     * @param radius The radius of the tube, in mm, that of the balls {@link #POINT_SCALE} times larger
     */
    CadDslSolid draw(double radius = PATH_RADIUS) {
        if (!found) throw new IllegalStateException("$this: no path to draw")
        double point = POINT_SCALE * radius
        CadDsl m = CadDsl.cd()
        m.position(path.first()) { sphere(point) }
        m.fuse {
            getLegs().eachWithIndex { Gap leg, int k ->
                List<Vec> bends = leg.path
                if (k > 0) position(bends.first()) { sphere(point) }
                position(bends.last()) { sphere(point) }
                for (int i = 0; i + 1 < bends.size(); i++) {
                    Vec a = bends[i], b = bends[i + 1]
                    double l = a.distance(b)
                    if (l < SAME_POINT) continue
                    position(a) { direction((b - a) * (1.0d / l)).cylinder(radius, l) }
                    if (i > 0) position(a) { sphere(BEND_SCALE * radius) }
                }
            }
            direction(Vec.vZ)
        }
        m
    }

    @Override
    String toString() {
        String.format('%s to %s: %s%.3f mm%s', from, to, found ? '' : 'at least ', length,
                via ? " by ${via.join(', ')}".toString() : '')
    }
}
