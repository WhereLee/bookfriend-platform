package com.bookfriend.foundation.core.ops;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

class DataRetentionJobTest {

    @Test
    void delegatesToArchiveServiceWithConfiguredRetentionDays() {
        ArchiveService archive = mock(ArchiveService.class);
        when(archive.archiveDue(7, 14, 90, 90)).thenReturn(3);
        DataRetentionJob job = new DataRetentionJob(archive, 7, 14, 90, 90);
        assertEquals(3, job.runOnce());
        verify(archive).archiveDue(7, 14, 90, 90);
    }
}
