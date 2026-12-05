//ISO-10303-21
grammar StepFile;

@header {
   package org.taack.cad.step.antlr;
}


step_file
    : 'ISO-10303-21;' header_section section 'END-ISO-10303-21;' EOF
    ;

header_section
    : header header_fd header_fn header_sc endsec
    ;

header_fd
    : 'FILE_DESCRIPTION' par nl
    ;

header_fn
    : 'FILE_NAME' par nl
    ;

header_sc
    : 'FILE_SCHEMA' par nl
    ;

endsec
    : 'ENDSEC' nl
    ;

empty_par
    : '(' ')'
    ;

par
    : '(' exp (sep exp)* ')' (sep exp)*
    | empty_par
    ;

exp
    : (
        par
        |
            (STRING_LITERAL
            | DOUBLE_NUMBER
            | INTEGER_NUMBER
            | REF_LITERAL
            | ASTERIX
            | FALSE
            | UNSPECIFIED
            | BOTH
            | LENGTH_MEASURE par
            | STERADIAN
            | NOT_KNOWN
            | TRUE
            | DOL
            | RADIAN
            | MILLI
            | METRE
            )
      )
    ;

header
    : 'HEADER' nl
    ;

section
    : data_header list_in_data+ endsec
    ;

data_header
    : 'DATA' nl
    ;


data
    : styled_item
    | presentation_layer_assignment
    | line
    | oriented_edge
    | cartesian_point
    | fill_area_style
    | axis2_placement_3d
    | direction
    | b_spline_curve_with_knots
    | surface_style_usage
    | vertex_point
    | b_spline_surface_with_knots
    | surface_style_fill_area
    | surface_side_style
    | color_rgb
    | vector
    | edge_curve
    | uncertainty_measure_with_unit
    | presentation_style_assignement
    | face_outer_bound
    | edge_loop
    | plane
    | advanced_face
    | fill_area_style_colour
    | mechanical_design_geometric_presentation_representation
    | circle
    | cylindrical_surface
    | face_bound
    | shape_definition_representation
    | product_definition_formation_with_specified_source
    | application_context
    | context_dependent_shape_representation
    | application_protocol_definition
    | spherical_surface
    | product_definition_shape
    | brep_with_voids
    | conical_surface
    | product
    | advanced_brep_shape_representation
    | closed_shell
    | oriented_closed_shell
    | next_assembly_usage_occurrence
    | manifold_solid_brep
    | shape_representation_relationship
    | item_defined_transformation
    | product_context
    | product_definition
    | shape_representation
    | product_related_product_category
    | product_definition_context
    ;

data_serie
    : serie_length_unit
    | serie_named_unit
    | serie_plane_angle_unit
    | serie_si_unit
    | serie_geometric_representation_context
    | serie_global_uncertainty_assigned_context
    | serie_global_unit_assigned_context
    | serie_representation_context
    | serie_bounded_curve
    | serie_b_spline_curve
    | serie_b_spline_curve_with_knots
    | serie_curve
    | serie_geometric_representation_item
    | serie_rational_b_spline_curve
    | serie_representation_item
    | serie_solid_angle_unit
    | serie_representation_relationship
    | serie_representation_relationship_with_transformation
    | serie_shape_representation_relationship
    | serie_bounded_surface
    | serie_b_spline_surface
    | serie_b_spline_surface_with_knots
    | serie_rational_b_spline_surface
    | serie_surface
    ;

 serie_length_unit
    : 'LENGTH_UNIT' par
    ;

 serie_named_unit
    : 'NAMED_UNIT' par
    ;

 serie_plane_angle_unit
    : 'PLANE_ANGLE_UNIT' par
    ;

 serie_si_unit
    : 'SI_UNIT' par
    ;

  serie_geometric_representation_context
    : 'GEOMETRIC_REPRESENTATION_CONTEXT' par
    ;

  serie_representation_relationship
    : 'REPRESENTATION_RELATIONSHIP' par
    ;

  serie_representation_relationship_with_transformation
    : 'REPRESENTATION_RELATIONSHIP_WITH_TRANSFORMATION' par
    ;

  serie_shape_representation_relationship
    : 'SHAPE_REPRESENTATION_RELATIONSHIP' par
    ;

  serie_global_uncertainty_assigned_context
    : 'GLOBAL_UNCERTAINTY_ASSIGNED_CONTEXT' par
    ;

  serie_global_unit_assigned_context
    : 'GLOBAL_UNIT_ASSIGNED_CONTEXT' par
    ;

  serie_representation_context
    : 'REPRESENTATION_CONTEXT' par
    ;

  serie_bounded_curve
    : 'BOUNDED_CURVE' par
    ;

  serie_b_spline_curve
    : 'B_SPLINE_CURVE' par
    ;

  serie_b_spline_curve_with_knots
    : 'B_SPLINE_CURVE_WITH_KNOTS' par
    ;

  serie_curve
    : 'CURVE' par
    ;

  serie_geometric_representation_item
    : 'GEOMETRIC_REPRESENTATION_ITEM' par
    ;

  serie_rational_b_spline_curve
    : 'RATIONAL_B_SPLINE_CURVE' par
    ;

  serie_representation_item
    : 'REPRESENTATION_ITEM' par
    ;

  serie_solid_angle_unit
    : 'SOLID_ANGLE_UNIT' par
    ;

  serie_bounded_surface
    : 'BOUNDED_SURFACE' par
    ;

  serie_b_spline_surface
    : 'B_SPLINE_SURFACE' par
    ;

  serie_b_spline_surface_with_knots
    : 'B_SPLINE_SURFACE_WITH_KNOTS' par
    ;

  serie_rational_b_spline_surface
    : 'RATIONAL_B_SPLINE_SURFACE' par
    ;

  serie_surface
    : 'SURFACE' par
    ;

list_in_data
    : REF_LITERAL '=(' data_serie+ ')' nl
    | REF_LITERAL '=' data
    ;

styled_item
    : 'STYLED_ITEM' par nl
    ;

circle
    : 'CIRCLE' par nl
    ;

brep_with_voids
    : 'BREP_WITH_VOIDS' par nl
    ;

cylindrical_surface
    : 'CYLINDRICAL_SURFACE' par nl
    ;

product
    : 'PRODUCT' par nl
    ;

closed_shell
    : 'CLOSED_SHELL' par nl
    ;

oriented_closed_shell
    : 'ORIENTED_CLOSED_SHELL' par nl
    ;

shape_definition_representation
    : 'SHAPE_DEFINITION_REPRESENTATION' par nl
    ;

face_bound
    : 'FACE_BOUND' par nl
    ;

product_definition_formation_with_specified_source
    : 'PRODUCT_DEFINITION_FORMATION_WITH_SPECIFIED_SOURCE' par nl
    ;

application_protocol_definition
    : 'APPLICATION_PROTOCOL_DEFINITION' par nl
    ;

conical_surface
    : 'CONICAL_SURFACE' par nl
    ;

next_assembly_usage_occurrence
    : 'NEXT_ASSEMBLY_USAGE_OCCURRENCE' par nl
    ;

presentation_layer_assignment
    : 'PRESENTATION_LAYER_ASSIGNMENT' par nl
    ;

mechanical_design_geometric_presentation_representation
    : 'MECHANICAL_DESIGN_GEOMETRIC_PRESENTATION_REPRESENTATION' par nl
    ;

context_dependent_shape_representation
    : 'CONTEXT_DEPENDENT_SHAPE_REPRESENTATION' par nl
    ;

application_context
    : 'APPLICATION_CONTEXT' par nl
    ;

spherical_surface
    : 'SPHERICAL_SURFACE' par nl
    ;

product_definition_shape
    : 'PRODUCT_DEFINITION_SHAPE' par nl
    ;

advanced_brep_shape_representation
    : 'ADVANCED_BREP_SHAPE_REPRESENTATION' par nl
    ;

cartesian_point
    : 'CARTESIAN_POINT' par nl
    ;

fill_area_style
    : 'FILL_AREA_STYLE' par nl
    ;

axis2_placement_3d
    : 'AXIS2_PLACEMENT_3D' par nl
    ;

direction
    : 'DIRECTION' par nl
    ;

vector
    : 'VECTOR' par nl
    ;

color_rgb
    : 'COLOUR_RGB' par nl
    ;

edge_curve
    : 'EDGE_CURVE' par nl
    ;

b_spline_curve_with_knots
    : 'B_SPLINE_CURVE_WITH_KNOTS' par nl
    ;

b_spline_surface_with_knots
    : 'B_SPLINE_SURFACE_WITH_KNOTS' par nl
    ;

surface_style_usage
    : 'SURFACE_STYLE_USAGE' par nl
    ;

advanced_face
    : 'ADVANCED_FACE' par nl
    ;

vertex_point
    : 'VERTEX_POINT' par nl
    ;

uncertainty_measure_with_unit
    : 'UNCERTAINTY_MEASURE_WITH_UNIT' par nl
    ;

face_outer_bound
    : 'FACE_OUTER_BOUND' par nl
    ;

edge_loop
    : 'EDGE_LOOP' par nl
    ;

surface_style_fill_area
    : 'SURFACE_STYLE_FILL_AREA' par nl
    ;

surface_side_style
    : 'SURFACE_SIDE_STYLE' par nl
    ;

presentation_style_assignement
    : 'PRESENTATION_STYLE_ASSIGNMENT' par nl
    ;

line
    : 'LINE' par nl
    ;

plane
    : 'PLANE' par nl
    ;

oriented_edge
    : 'ORIENTED_EDGE' par nl
    ;

fill_area_style_colour
    : 'FILL_AREA_STYLE_COLOUR' par nl
    ;

manifold_solid_brep
    : 'MANIFOLD_SOLID_BREP' par nl
    ;

shape_representation_relationship
    : 'SHAPE_REPRESENTATION_RELATIONSHIP' par nl
    ;

item_defined_transformation
    : 'ITEM_DEFINED_TRANSFORMATION' par nl
    ;

product_context
    : 'PRODUCT_CONTEXT' par nl
    ;

product_definition
    : 'PRODUCT_DEFINITION' par nl
    ;

shape_representation
    : 'SHAPE_REPRESENTATION' par nl
    ;

product_related_product_category
    : 'PRODUCT_RELATED_PRODUCT_CATEGORY' par nl
    ;

product_definition_context
    : 'PRODUCT_DEFINITION_CONTEXT' par nl
    ;

DOUBLE_NUMBER
    : [-0-9.E]+
    ;

INTEGER_NUMBER
    : [0-9]+
    ;

ASTERIX
    : '*'
    ;

BOTH
    : '.BOTH.'
    ;

FALSE
    : '.F.'
    ;

NOT_KNOWN
    : '.NOT_KNOWN.'
    ;

DOL
    : '$'
    ;

TRUE
    : '.T.'
    ;

RADIAN
    : '.RADIAN.'
    ;

UNSPECIFIED
    : '.UNSPECIFIED.'
    ;

MILLI
    : '.MILLI.'
    ;

METRE
    : '.METRE.'
    ;

REF_LITERAL
    : '#' INTEGER_NUMBER
    ;

STRING_LITERAL
    : QUOTE (ESC | .)*? QUOTE
    ;

QUOTE
    : '\''
    ;

LENGTH_MEASURE
    : 'LENGTH_MEASURE'
    ;

STERADIAN
    : '.STERADIAN.'
    ;

ESC: '\\"';

sep
    : ','
    ;

nl
    : ';'
    ;

WS
    : [ \t\r\n\f]+ -> skip
    ;