package org.taack.cad.step.part21

import groovy.transform.CompileStatic
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNull
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

@CompileStatic
class StepDataTest {
    @TempDir
    File dir

    private StepData read(String data) {
        File f = new File(dir, 'test.step')
        f.text = """\
            ISO-10303-21;
            HEADER;
            FILE_DESCRIPTION(('test'),'2;1');
            FILE_NAME('test.step','2026-12-18T00:00:00',(''),(''),'','','');
            FILE_SCHEMA(('AUTOMOTIVE_DESIGN'));
            ENDSEC;
            DATA;
            $data
            ENDSEC;
            END-ISO-10303-21;
            """.stripIndent()
        StepData.read(f)
    }

    @Test
    void "Simple entities have their parameters typed"() {
        StepData d = read("""\
            #1 = CARTESIAN_POINT('it''s',(0.,-1.5E-01,2.));
            #2 = ORIENTED_EDGE('',*,*,#1,.T.);
            #3 = UNCERTAINTY_MEASURE_WITH_UNIT(LENGTH_MEASURE(1.E-07),#1,'',\$);
            /* a comment */
            #4 = PRODUCT_RELATED_PRODUCT_CATEGORY('part',\$,(#1,#2));""")
        assertEquals("it's", d[1L][0])
        assertEquals([0d, -0.15d, 2d], d[1L][1])
        assertEquals(Entity.DERIVED, d[2L][1])
        assertEquals(d[1L], d.ref(d[2L][3]))
        assertTrue(StepData.bool(d[2L][4]))
        assertEquals(1e-7d, StepData.number(d[3L][0]), 1e-20)
        assertNull(d[3L][3])
        assertEquals([d[1L], d[2L]], d.refs(d[4L][2]))
        assertEquals('test.step', d.header['FILE_NAME'][0])
    }

    @Test
    void "Complex entities have the records of each of their types"() {
        StepData d = read("""\
            #1 = ( LENGTH_UNIT() NAMED_UNIT(*) SI_UNIT(.MILLI.,.METRE.) );""")
        assertTrue(d[1L].complex)
        assertTrue(d[1L].is('SI_UNIT') && d[1L].is('LENGTH_UNIT'))
        assertEquals('MILLI', StepData.enumName(d[1L].params('SI_UNIT')[0]))
        assertEquals('LENGTH_UNIT+NAMED_UNIT+SI_UNIT', d[1L].type)
    }

    @Test
    void "Syntax errors give the line"() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException) { read('#1 = POINT((0.,0.);') }
        assertTrue(e.message.startsWith('test.step:8:'), e.message)
    }
}
