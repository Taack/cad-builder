/*
 * The exchange structure of ISO 10303-21 (STEP physical file): its syntax only, whatever the schema (AP203, AP214,
 * AP242...). What the entities mean is read from the records, see org.taack.cad.step.part21.
 */
grammar StepFile;

@header {
   package org.taack.cad.step.antlr;
}

exchangeFile
    : 'ISO-10303-21' ';' headerSection dataSection+ 'END-ISO-10303-21' ';' EOF
    ;

headerSection
    : 'HEADER' ';' (simpleRecord ';')* 'ENDSEC' ';'
    ;

dataSection
    : 'DATA' ('(' parameterList? ')')? ';' entityInstance* 'ENDSEC' ';'
    ;

entityInstance
    : INSTANCE_NAME '=' (simpleRecord | complexRecord) ';'
    ;

// An entity of several types, one record each, e.g. ( LENGTH_UNIT() NAMED_UNIT(*) SI_UNIT(.MILLI.,.METRE.) )
complexRecord
    : '(' simpleRecord+ ')'
    ;

simpleRecord
    : KEYWORD '(' parameterList? ')'
    ;

parameterList
    : parameter (',' parameter)*
    ;

parameter
    : KEYWORD '(' parameter ')'     # typed
    | '(' parameterList? ')'        # list
    | INSTANCE_NAME                 # reference
    | STRING                        # string
    | ENUMERATION                   # enumeration
    | REAL                          # real
    | INTEGER                       # integer
    | BINARY                        # binary
    | '$'                           # unset
    | '*'                           # derived
    ;

INSTANCE_NAME
    : '#' [0-9]+
    ;

KEYWORD
    : '!'? [A-Za-z_] [A-Za-z0-9_]*
    ;

REAL
    : [+-]? [0-9]+ '.' [0-9]* ([Ee] [+-]? [0-9]+)?
    ;

INTEGER
    : [+-]? [0-9]+
    ;

// Quotes are doubled inside a string
STRING
    : '\'' ('\'\'' | ~'\'')* '\''
    ;

ENUMERATION
    : '.' [A-Za-z_] [A-Za-z0-9_]* '.'
    ;

BINARY
    : '"' [0-9A-Fa-f]* '"'
    ;

COMMENT
    : '/*' .*? '*/' -> skip
    ;

WS
    : [ \t\r\n\f]+ -> skip
    ;
