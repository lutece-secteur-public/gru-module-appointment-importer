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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Iterator;

import javax.xml.parsers.ParserConfigurationException;

import org.apache.poi.UnsupportedFileFormatException;
import org.apache.poi.ooxml.POIXMLException;
import org.apache.poi.openxml4j.exceptions.OpenXML4JException;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.util.XMLHelper;
import org.apache.poi.xssf.eventusermodel.ReadOnlySharedStringsTable;
import org.apache.poi.xssf.eventusermodel.XSSFReader;
import org.apache.poi.xssf.eventusermodel.XSSFSheetXMLHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.XMLReader;

import fr.paris.lutece.plugins.appointment.modules.importer.business.AppointmentExcelValidationResult;
import fr.paris.lutece.portal.service.util.RepeatedErrorLog;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import jakarta.enterprise.context.ApplicationScoped;

/**
 * Reads and fully validates the first sheet of an XLSX file before it is persisted.
 */
@ApplicationScoped
public class AppointmentExcelReader
{
    private static final Logger LOGGER = LogManager.getLogger( );
    /**
     * Reads and validates a workbook.
     *
     * @param workbook
     *            the XLSX file content
     * @param settings
     *            what the validation depends on
     * @return the valid rows and every error found; an unreadable file gives a single workbook error
     */
    public AppointmentExcelValidationResult read( byte [ ] workbook, ImportValidationSettings settings )
    {
        AppointmentSheetReader sheetReader = new AppointmentSheetReader( settings );
        OPCPackage opcPackage = null;
        try
        {
            opcPackage = OPCPackage.open( new ByteArrayInputStream( workbook ) );
            XSSFReader xssfReader = new XSSFReader( opcPackage );
            Iterator<InputStream> iterSheets = xssfReader.getSheetsData( );
            if ( iterSheets.hasNext( ) )
            {
                try ( InputStream sheet = iterSheets.next( ) )
                {
                    XMLReader xmlParser = XMLHelper.newXMLReader( );
                    xmlParser.setContentHandler( new XSSFSheetXMLHandler( xssfReader.getStylesTable( ), new ReadOnlySharedStringsTable( opcPackage ),
                            sheetReader, sheetReader.getFormatter( ), false ) );
                    xmlParser.parse( new InputSource( sheet ) );
                }
            }
        }
        catch( IOException | OpenXML4JException | SAXException | ParserConfigurationException | UnsupportedFileFormatException | POIXMLException e )
        {
            LOGGER.debug( "Appointment import: unreadable workbook ({})", RepeatedErrorLog.describe( e ) );

            return sheetReader.unreadable( );
        }
        finally
        {
            if ( opcPackage != null )
            {
                opcPackage.revert( );
            }
        }

        return sheetReader.getResult( );
    }
}
