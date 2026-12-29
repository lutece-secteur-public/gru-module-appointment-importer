/*
 * Copyright (c) 2002-2026, City of Paris
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions
 * are met:
 *
 *  1. Redistributions of source code must retain the above copyright notice
 *     and the following disclaimer.
 *
 *  2. Redistributions in binary form must reproduce the above copyright notice
 *     and the following disclaimer in the documentation and/or other materials
 *     provided with the distribution.
 *
 *  3. Neither the name of 'Mairie de Paris' nor 'Lutece' nor the names of its
 *     contributors may be used to endorse or promote products derived from
 *     this software without specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
 * ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDERS OR CONTRIBUTORS BE
 * LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
 * CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
 * SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
 * INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
 * CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 * ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
 * POSSIBILITY OF SUCH DAMAGE.
 *
 * License 1.0
 */
package fr.paris.lutece.plugins.appointment.modules.importer.service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.apache.commons.lang3.StringUtils;

import fr.paris.lutece.plugins.appointment.business.slot.Slot;
import fr.paris.lutece.plugins.appointment.modules.importer.business.AppointmentImportAppointment;
import fr.paris.lutece.plugins.appointment.modules.importer.business.AppointmentImportBatch;
import fr.paris.lutece.plugins.appointment.modules.importer.business.AppointmentImportFile;
import fr.paris.lutece.plugins.appointment.modules.importer.business.AppointmentImportHome;
import fr.paris.lutece.plugins.appointment.modules.importer.business.AppointmentImportStatus;
import fr.paris.lutece.plugins.appointment.modules.importer.business.ImportColumns;
import fr.paris.lutece.portal.service.daemon.Daemon;
import fr.paris.lutece.portal.service.util.RepeatedErrorLog;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import fr.paris.lutece.portal.service.util.AppPropertiesService;
import jakarta.enterprise.inject.spi.CDI;

/**
 * Daemon which creates the appointments.
 * <p>
 * A batch is taken atomically before being processed, so that several instances of the webapp never process the same batch. A batch left in
 * {@code PROCESSING} for longer than {@code appointment-importer.processing.timeoutMinutes} (the instance stopped while processing it) is taken over;
 * the row that was being saved at that moment is put in error, since its appointment may have been created.
 * </p>
 * <p>
 * A file is closed by the instance that closes its last batch. When two instances close the last two batches of a file at the same time, each may
 * still see the other batch running: the next run closes such a file.
 * </p>
 */
public final class AppointmentImportDaemon extends Daemon
{
    private static final Logger LOGGER = LogManager.getLogger( );
    private static final String PROPERTY_PROCESSING_TIMEOUT = "appointment-importer.processing.timeoutMinutes";
    private static final int DEFAULT_PROCESSING_TIMEOUT = 30;
    private static final String MESSAGE_INTERRUPTED = "module.appointment.importer.error.import.interrupted";

    // The daemon is built by the core from the plugin descriptor, outside CDI
    private final AppointmentServiceImporter _importer = CDI.current( ).select( AppointmentServiceImporter.class ).get( );

    @Override
    public synchronized void run( )
    {
        String strToken = UUID.randomUUID( ).toString( );
        LocalDateTime dtStaleBefore = LocalDateTime.now( ).minusMinutes( AppPropertiesService.getPropertyInt( PROPERTY_PROCESSING_TIMEOUT,
                DEFAULT_PROCESSING_TIMEOUT ) );
        int nTakenOver = 0;
        int nProcessed = 0;
        int nFilesClosed = 0;
        for ( AppointmentImportBatch batch : AppointmentImportHome.findBatchesByStatus( AppointmentImportStatus.PROCESSING ) )
        {
            if ( AppointmentImportHome.claimStaleBatch( batch.getIdImportBatch( ), dtStaleBefore, strToken ) )
            {
                LOGGER.error( "Appointment import: batch={} was abandoned while processing, taking it over; {} row(s) to check by hand", batch.getIdImportBatch( ),
                        interruptProcessingRows( batch ) );
                process( batch );
                nTakenOver++;
            }
        }
        for ( AppointmentImportBatch batch : AppointmentImportHome.findBatchesByStatus( AppointmentImportStatus.PENDING ) )
        {
            if ( AppointmentImportHome.claimPendingBatch( batch.getIdImportBatch( ), strToken ) )
            {
                process( batch );
                nProcessed++;
            }
        }
        for ( int nFileId : AppointmentImportHome.findFileIdsToClose( ) )
        {
            closeFile( nFileId );
            nFilesClosed++;
        }
        setLastRunLogs( "Appointment import: " + nProcessed + " batch(es) processed, " + nTakenOver + " abandoned batch(es) taken over, " + nFilesClosed
                + " file(s) closed" );
    }

    /**
     * Puts in error the rows that were being saved when the processing of the batch stopped: their appointment may exist, they must be checked by hand
     * rather than created twice.
     *
     * @param batch the abandoned batch
     * @return the number of rows to check
     */
    private int interruptProcessingRows( AppointmentImportBatch batch )
    {
        int nRows = 0;
        for ( AppointmentImportAppointment row : AppointmentImportHome.findAppointmentsByBatch( batch.getIdImportBatch( ),
                AppointmentImportStatus.PROCESSING ) )
        {
            AppointmentImportException e = new AppointmentImportException( AppointmentImportException.INTERRUPTED, MESSAGE_INTERRUPTED );
            AppointmentImportHome.markAppointmentError( row.getIdImportAppointment( ), e.getCode( ), e.getMessage( ) );
            nRows++;
        }
        return nRows;
    }

    /**
     * Prepares the appointment slot, then creates one appointment for each pending row.
     * If slot preparation fails every pending row is immediately marked {@code ERROR} and the batch is closed.
     * Each row is processed independently; a failure on one row does not abort the others.
     * The batch status is set to {@code COMPLETED} or {@code COMPLETED_WITH_ERRORS} when all rows are done,
     * then the parent file status is updated accordingly.
     *
     * @param batch the batch to process, taken by this daemon
     */
    private void process( AppointmentImportBatch batch )
    {
        List<Slot> listSlots;
        AppointmentFormEntries formEntries;
        try
        {
            listSlots = _importer.prepareSlots( batch.getIdForm( ), batch.getStartingDateTime( ), batch.getEndingDateTime( ) );
            formEntries = AppointmentFormEntries.load( batch.getIdForm( ), ImportColumns.fromProperties( ) );
        }
        catch( AppointmentImportException e )
        {
            failPendingRows( batch, e.getCode( ), e.getMessage( ) );
            logFailure( e, "batch=" + batch.getIdImportBatch( ) );
            closeBatch( batch, AppointmentImportStatus.COMPLETED_WITH_ERRORS );
            return;
        }
        catch( RuntimeException e )
        {
            String strMessage = StringUtils.defaultIfBlank( e.getMessage( ), e.getClass( ).getSimpleName( ) );
            failPendingRows( batch, AppointmentImportException.SAVE_FAILED, strMessage );
            LOGGER.error( "Appointment import: batch={}; unexpected error, its rows are in error: {}", batch.getIdImportBatch( ), RepeatedErrorLog.describe( e ) );
            closeBatch( batch, AppointmentImportStatus.COMPLETED_WITH_ERRORS );
            return;
        }
        AppointmentImportFile file = AppointmentImportHome.findFile( batch.getIdImportFile( ) );
        String strAdminAccessCode = file == null ? null : file.getAdminAccessCode( );
        int nCreated = 0;
        int nRefused = 0;
        int nFailed = 0;
        for ( AppointmentImportAppointment row : AppointmentImportHome.findAppointmentsByBatch( batch.getIdImportBatch( ), AppointmentImportStatus.PENDING ) )
        {
            String strCode = processRow( batch, row, strAdminAccessCode, formEntries, listSlots, nFailed > 0 );
            if ( strCode == null )
            {
                nCreated++;
            }
            else if ( AppointmentImportException.SAVE_FAILED.equals( strCode ) )
            {
                nFailed++;
            }
            else
            {
                nRefused++;
            }
            AppointmentImportHome.touchBatch( batch.getIdImportBatch( ) );
        }
        LOGGER.info( "Appointment import: batch={}; {} row(s) created, {} refused, {} failed", batch.getIdImportBatch( ), nCreated, nRefused, nFailed );
        if ( !AppointmentImportHome.findAppointmentsByBatch( batch.getIdImportBatch( ), AppointmentImportStatus.PENDING ).isEmpty( ) )
        {
            // A row was retried while the batch was being processed: the next run takes the batch again
            AppointmentImportHome.updateBatchStatus( batch.getIdImportBatch( ), AppointmentImportStatus.PENDING );
            return;
        }
        closeBatch( batch, AppointmentImportHome.batchHasErrors( batch.getIdImportBatch( ) ) ? AppointmentImportStatus.COMPLETED_WITH_ERRORS
                : AppointmentImportStatus.COMPLETED );
    }

    /**
     * Creates the appointment of a row and records the outcome.
     *
     * @param batch              the batch of the row
     * @param row                the row
     * @param strAdminAccessCode the administrator who uploaded the file
     * @param formEntries        the fields of the form
     * @param listSlots          the slots of the batch
     * @param bFailureLogged     true if a failure of the save of another row of the batch is already in the logs
     * @return the error code, null if the appointment is created
     */
    private String processRow( AppointmentImportBatch batch, AppointmentImportAppointment row, String strAdminAccessCode,
            AppointmentFormEntries formEntries, List<Slot> listSlots, boolean bFailureLogged )
    {
        AppointmentImportHome.markAppointmentProcessing( row.getIdImportAppointment( ) );
        try
        {
            Map<String, String> mapGeneric = new LinkedHashMap<>( AppointmentImportJsonService.readMap( row.getGenericAttributesJson( ) ) );
            Map<String, String> mapFormFields = AppointmentImportJsonService.readMap( row.getFormFieldsJson( ) );
            int nAppointmentId = _importer.importAppointment( batch.getIdForm( ), strAdminAccessCode, mapGeneric, mapFormFields, formEntries, listSlots );
            AppointmentImportHome.markAppointmentCreated( row.getIdImportAppointment( ), nAppointmentId );
            return null;
        }
        catch( AppointmentImportException e )
        {
            AppointmentImportHome.markAppointmentError( row.getIdImportAppointment( ), e.getCode( ), e.getMessage( ) );
            logRowFailure( e, e.getCode( ), batch, row, bFailureLogged );
            return e.getCode( );
        }
        catch( RuntimeException e )
        {
            String strMessage = StringUtils.defaultIfBlank( e.getMessage( ), e.getClass( ).getSimpleName( ) );
            AppointmentImportHome.markAppointmentError( row.getIdImportAppointment( ), AppointmentImportException.SAVE_FAILED, strMessage );
            logRowFailure( e, AppointmentImportException.SAVE_FAILED, batch, row, bFailureLogged );
            return AppointmentImportException.SAVE_FAILED;
        }
    }

    /**
     * Logs why a batch could not be created. A slot closed, full, missing or not aligned, or a form deactivated, is an outcome of the import, kept in the
     * rows and in the reports: it is logged as an information. A failure of the save itself is an error, written without its message, which may
     * quote a value of the file.
     *
     * @param e          the failure
     * @param strContext the batch
     */
    private static void logFailure( AppointmentImportException e, String strContext )
    {
        if ( AppointmentImportException.SAVE_FAILED.equals( e.getCode( ) ) )
        {
            LOGGER.error( "Appointment import: {}; code={}; {}", strContext, e.getCode( ), RepeatedErrorLog.describe( e ) );
        }
        else
        {
            LOGGER.info( "Appointment import: {}; code={}; {}", strContext, e.getCode( ), e.getMessage( ) );
        }
    }

    /**
     * Logs why a row could not be created. The outcome is kept in the row and in the reports, and the summary of the batch counts it: only the first
     * failure of the save of a batch is an error. It is written without the message of the exception, which may quote a value of the row.
     *
     * @param e              the failure
     * @param strCode        the error code
     * @param batch          the batch of the row
     * @param row            the row
     * @param bFailureLogged true if a failure of the save of another row of the batch is already in the logs
     */
    private static void logRowFailure( RuntimeException e, String strCode, AppointmentImportBatch batch, AppointmentImportAppointment row,
            boolean bFailureLogged )
    {
        if ( AppointmentImportException.SAVE_FAILED.equals( strCode ) && !bFailureLogged )
        {
            LOGGER.error( "Appointment import: batch={}; line={}; code={}; {}; the other failures of the batch are only counted", batch.getIdImportBatch( ),
                    row.getSourceLineNumber( ), strCode, RepeatedErrorLog.describe( e ) );
        }
        else
        {
            LOGGER.debug( "Appointment import: batch={}; line={}; code={}; {}", batch.getIdImportBatch( ), row.getSourceLineNumber( ), strCode,
                    RepeatedErrorLog.describe( e ) );
        }
    }

    /**
     * Puts every pending row of a batch in error.
     *
     * @param batch      the batch
     * @param strCode    the error code
     * @param strMessage the error message
     */
    private void failPendingRows( AppointmentImportBatch batch, String strCode, String strMessage )
    {
        for ( AppointmentImportAppointment row : AppointmentImportHome.findAppointmentsByBatch( batch.getIdImportBatch( ), AppointmentImportStatus.PENDING ) )
        {
            AppointmentImportHome.markAppointmentError( row.getIdImportAppointment( ), strCode, strMessage );
        }
    }

    /**
     * Sets the final status of a batch, then of its file once all its batches are done.
     *
     * @param batch     the batch
     * @param strStatus the final status of the batch
     */
    private void closeBatch( AppointmentImportBatch batch, String strStatus )
    {
        AppointmentImportHome.updateBatchStatus( batch.getIdImportBatch( ), strStatus );
        List<AppointmentImportBatch> listBatches = AppointmentImportHome.findBatchesByFile( batch.getIdImportFile( ) );
        boolean bPending = listBatches.stream( ).anyMatch(
                b -> AppointmentImportStatus.PENDING.equals( b.getStatus( ) ) || AppointmentImportStatus.PROCESSING.equals( b.getStatus( ) ) );
        if ( !bPending )
        {
            closeFile( batch.getIdImportFile( ) );
        }
    }

    /**
     * Sets the final status of a file whose batches are all done.
     *
     * @param nFileId the {@code id_import_file}
     */
    private void closeFile( int nFileId )
    {
        AppointmentImportHome.updateFileStatus( nFileId,
                AppointmentImportHome.fileHasErrors( nFileId ) ? AppointmentImportStatus.COMPLETED_WITH_ERRORS : AppointmentImportStatus.COMPLETED );
    }
}
