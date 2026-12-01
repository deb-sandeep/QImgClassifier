package com.sandy.sconsole.nxr;

import java.util.List;

/**
 * A transcription split into its parts, each as plain text
 * ({@link Preprocessor#plain}), as the trainer's {@code parse} gives them.
 *
 * @param stem       the question before its options, statements included
 * @param options    the options, in order; empty if it has none
 * @param statements how many marker lines come before the options
 * @param figure     the figure lines before the options; "" if none
 * @param passage    an LCT question's passage; "" for any other. The model
 *        doesn't read it
 */
record Parsed( String stem, List<String> options, int statements,
               String figure, String passage ) {

    /** Stem, figure and options as one string: what the gate and cues read. */
    String full() {

        StringBuilder sb = new StringBuilder( stem ).append( ' ' )
                                                    .append( figure ) ;
        for( String o : options ) sb.append( ' ' ).append( o ) ;
        return Preprocessor.strip( sb.toString() ) ;
    }
}
