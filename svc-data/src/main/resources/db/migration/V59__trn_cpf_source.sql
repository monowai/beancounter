-- V59: How a payslip's CPF was set, on its CPF legs (CALCULATED or KEYED). Null on every other
-- transaction. Payslip legs recorded before this column read back as KEYED when they carry CPF.
ALTER TABLE trn ADD COLUMN IF NOT EXISTS cpf_source VARCHAR(16);
