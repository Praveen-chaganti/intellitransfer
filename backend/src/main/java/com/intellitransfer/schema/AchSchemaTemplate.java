package com.intellitransfer.schema;

import static com.intellitransfer.schema.SchemaDefinition.DataType.*;
import static com.intellitransfer.schema.SchemaDefinition.Requirement.*;
import static com.intellitransfer.schema.SchemaDefinition.Sensitivity.*;

import java.util.List;

import com.intellitransfer.schema.SchemaDefinition.DataType;
import com.intellitransfer.schema.SchemaDefinition.Field;
import com.intellitransfer.schema.SchemaDefinition.Layout;
import com.intellitransfer.schema.SchemaDefinition.Requirement;
import com.intellitransfer.schema.SchemaDefinition.Sensitivity;

final class AchSchemaTemplate {
    private AchSchemaTemplate() {}

    static SchemaDefinition create() {
        return new SchemaDefinition("Nacha ACH PPD and CCD", "ACH / fixed-width ASCII",
                "Schema for forward PPD and CCD batches. Confirm required fields and allowed values against the bank's implementation guide.",
                "https://achdevguide.nacha.org/index.php/ach-file-details", List.of(
                layout("File header", "Position 1 is 1", "Identifies the sender, receiver, and file.",
                    field("record_type",STRING,1,1,REQUIRED,"1","File header discriminator."),
                    field("priority_code",STRING,2,3,REQUIRED,"01","File priority code."),
                    field("immediate_destination",STRING,4,13,REQUIRED,"Blank followed by 9 digits","Identifies the receiving institution."),
                    field("immediate_origin",STRING,14,23,REQUIRED,"10 characters","Routing or customer identifier as agreed with the bank."),
                    field("creation_date",DATE,24,29,REQUIRED,"YYMMDD","Calendar date the file was created."),
                    field("creation_time",TIME,30,33,OPTIONAL,"HHMM","Time the file was created."),
                    field("file_id_modifier",STRING,34,34,REQUIRED,"A–Z or 0–9","Distinguishes files created on the same day."),
                    field("record_size",INTEGER,35,37,REQUIRED,"094","Number of characters per record."),
                    field("blocking_factor",INTEGER,38,39,REQUIRED,"10","Number of records per block."),
                    field("format_code",STRING,40,40,REQUIRED,"1","Format indicator."),
                    field("destination_name",STRING,41,63,OPTIONAL,null,"Receiving institution name."),
                    sensitive("origin_name",STRING,64,86,OPTIONAL,REVIEW,NO,null,"Sending institution or company name."),
                    sensitive("reference_code",STRING,87,94,OPTIONAL,REVIEW,REVIEW,null,"Sender-defined reference.")),
                layout("Batch header", "Position 1 is 5, positions 51–53 are PPD or CCD", "Defines the originator and rules for the batch.",
                    field("record_type",STRING,1,1,REQUIRED,"5","Batch header discriminator."),
                    field("service_class",STRING,2,4,REQUIRED,"200, 220, or 225","Indicates whether the batch contains credits, debits, or both."),
                    field("company_name",STRING,5,20,REQUIRED,null,"Name used to identify the originating company."),
                    sensitive("company_discretionary_data",STRING,21,40,OPTIONAL,REVIEW,REVIEW,null,"Originator or bank-specific processing data."),
                    field("company_id",STRING,41,50,REQUIRED,null,"Originator identifier assigned by its bank."),
                    field("standard_entry_class",STRING,51,53,REQUIRED,"PPD or CCD","Identifies the batch entry class."),
                    field("entry_description",STRING,54,63,REQUIRED,null,"Purpose or description shown for the entries."),
                    field("descriptive_date",STRING,64,69,OPTIONAL,null,"Originator-provided display date."),
                    field("effective_entry_date",DATE,70,75,CONDITIONAL,"YYMMDD","Requested posting date, subject to bank rules."),
                    field("settlement_date",STRING,76,78,CONDITIONAL,"Julian day","Settlement date populated by the ACH operator."),
                    field("originator_status",STRING,79,79,REQUIRED,null,"Code identifying originator status."),
                    field("originating_dfi_id",STRING,80,87,REQUIRED,"8 digits","Originating institution routing prefix."),
                    field("batch_number",STRING,88,94,REQUIRED,"7 digits","Sequence that matches the batch control.")),
                layout("Entry detail", "Position 1 is 6 within a PPD or CCD batch", "Describes an individual credit or debit entry.",
                    field("record_type",STRING,1,1,REQUIRED,"6","Entry discriminator."),
                    field("transaction_code",STRING,2,3,REQUIRED,"2 digits","Identifies the entry direction and account type."),
                    field("receiving_dfi_id",STRING,4,11,REQUIRED,"8 digits","Receiving institution routing prefix."),
                    field("routing_check_digit",STRING,12,12,REQUIRED,"1 digit","Final digit of the receiving routing number."),
                    sensitive("dfi_account_number",STRING,13,29,REQUIRED,YES,NO,null,"Receiver's bank account identifier, preserving leading zeroes."),
                    field("amount",DECIMAL,30,39,REQUIRED,"10 digits, implied 2 decimals","Transaction amount in dollars with an implied cents scale."),
                    sensitive("receiver_id",STRING,40,54,OPTIONAL,REVIEW,REVIEW,null,"Optional originator-assigned receiver reference."),
                    sensitive("receiver_name",STRING,55,76,REQUIRED,YES,NO,null,"Name used to identify the receiving person or organization."),
                    sensitive("discretionary_data",STRING,77,78,OPTIONAL,REVIEW,REVIEW,null,"Originator or bank-specific processing code."),
                    field("addenda_indicator",STRING,79,79,REQUIRED,"0 or 1","Shows whether an addenda record follows."),
                    field("trace_number",STRING,80,94,REQUIRED,"15 digits","Originating bank's entry identifier.")),
                layout("Addenda", "Position 1 is 7 and positions 2–3 are 05", "Carries additional payment information for the entry.",
                    field("record_type",STRING,1,1,REQUIRED,"7","Addenda discriminator."),
                    field("addenda_type",STRING,2,3,REQUIRED,"05","Payment-related addenda type."),
                    sensitive("payment_information",STRING,4,83,CONDITIONAL,REVIEW,REVIEW,null,"Free-form payment information. Some uses require specific content."),
                    field("addenda_sequence",STRING,84,87,REQUIRED,"0001","Sequence for the permitted addenda."),
                    field("entry_detail_sequence",STRING,88,94,REQUIRED,"7 digits","Matches the ending digits of the entry trace.")),
                layout("Batch control", "Position 1 is 8", "Summarizes one batch.",
                    field("record_type",STRING,1,1,REQUIRED,"8","Batch control discriminator."),
                    field("service_class",STRING,2,4,REQUIRED,"200, 220, or 225","Matches the batch header service class."),
                    field("entry_and_addenda_count",INTEGER,5,10,REQUIRED,"6 digits","Number of entries plus addenda in the batch."),
                    field("entry_hash",STRING,11,20,REQUIRED,"10 digits","Checksum derived from the receiving institution identifiers."),
                    field("debit_total",DECIMAL,21,32,REQUIRED,"12 digits, implied 2 decimals","Total debit amounts in this batch."),
                    field("credit_total",DECIMAL,33,44,REQUIRED,"12 digits, implied 2 decimals","Total credit amounts in this batch."),
                    field("company_id",STRING,45,54,REQUIRED,null,"Matches the batch header originator identifier."),
                    field("message_authentication_code",STRING,55,73,OPTIONAL,null,"Authentication field used when agreed with the bank."),
                    field("reserved",STRING,74,79,REQUIRED,"Spaces","Reserved field."),
                    field("originating_dfi_id",STRING,80,87,REQUIRED,"8 digits","Originating institution routing prefix."),
                    field("batch_number",STRING,88,94,REQUIRED,"7 digits","Matches the opening batch number.")),
                layout("File control", "Position 1 is 9 and the record is not padding", "Summarizes all batches in the file.",
                    field("record_type",STRING,1,1,REQUIRED,"9","File control discriminator."),
                    field("batch_count",INTEGER,2,7,REQUIRED,"6 digits","Total number of batches."),
                    field("block_count",INTEGER,8,13,REQUIRED,"6 digits","Number of blocks of ten records."),
                    field("entry_and_addenda_count",INTEGER,14,21,REQUIRED,"8 digits","Total entries plus addenda."),
                    field("entry_hash",STRING,22,31,REQUIRED,"10 digits","File checksum derived from the batch hashes."),
                    field("debit_total",DECIMAL,32,43,REQUIRED,"12 digits, implied 2 decimals","Total debit amounts in this file."),
                    field("credit_total",DECIMAL,44,55,REQUIRED,"12 digits, implied 2 decimals","Total credit amounts in this file."),
                    field("reserved",STRING,56,94,REQUIRED,"Spaces","Reserved field.")),
                layout("Block padding", "All 94 positions are 9", "Pads the file to the next ten-record block when needed.",
                    field("padding",STRING,1,94,CONDITIONAL,"94 nines","Padding record after the file control."))
        ));
    }

    private static Layout layout(String name, String selector, String description, Field... fields) {
        return new Layout(name,selector,description,94,List.of(fields));
    }

    private static Field field(String name, DataType type, int start, int end, Requirement required,
                               String valueFormat, String description) {
        return sensitive(name,type,start,end,required,NO,NO,valueFormat,description);
    }

    private static Field sensitive(String name, DataType type, int start, int end, Requirement required,
                                   Sensitivity pii, Sensitivity pci, String valueFormat, String description) {
        return new Field(name,type,description,required,pii,pci,valueFormat,start,end);
    }
}
