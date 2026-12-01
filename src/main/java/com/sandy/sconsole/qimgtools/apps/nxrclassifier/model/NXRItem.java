package com.sandy.sconsole.qimgtools.apps.nxrclassifier.model;

import com.sandy.sconsole.qimgtools.core.model.QTask;
import com.sandy.sconsole.qimgtools.core.review.QuestionLocator;
import com.sandy.sconsole.qimgtools.core.server.ServerQuestion;

/**
 * One question awaiting its NXR label, as loaded. Immutable; what happens to
 * it later (its label, the server's answer) lives in the table model.
 *
 * @param question       the question as the server sent it
 * @param task           the question's local images; null if they could
 *        not be found
 * @param problem        why {@code task} is null; null otherwise
 * @param transcription  the question's transcription from the local
 *        database, what the classifier reads; null if it has none
 * @param untranscribed  why {@code transcription} is null; null otherwise
 */
public record NXRItem( ServerQuestion question, QTask task, String problem,
                       String transcription, String untranscribed ) {

    /**
     * The item of a question {@code located} in the question bank, with its
     * {@code transcription}, or why it has none.
     */
    public static NXRItem of( QuestionLocator.Located located,
                              String transcription, String untranscribed ) {
        return new NXRItem( located.question(), located.task(),
                            located.problem(), transcription, untranscribed ) ;
    }

    /** The question's numeric server id. */
    public int id() {
        return question.getId() ;
    }

    /**
     * True if the question's images were found, so it can be seen and
     * asked of the AI.
     */
    public boolean hasImages() {
        return task != null ;
    }

    /** True if it has a transcription, so the classifier can label it. */
    public boolean isTranscribed() {
        return transcription != null ;
    }

    @Override
    public String toString() {
        return question.getId() + " " + question.getQuestionId() ;
    }
}
