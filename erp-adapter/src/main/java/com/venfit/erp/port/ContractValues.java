package com.venfit.erp.port;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;

import com.venfit.erp.ApiException;
import com.venfit.erp.port.ErpModels.CompletedReceipt;
import com.venfit.erp.port.ErpModels.CompletedReceipts;

public final class ContractValues {

	private static final String KEY_PATTERN = "[0-9a-fA-F]{32}";
	private static final String REFERENCE_PATTERN = "[A-Za-z0-9_-]{1,64}";
	private static final String MAILBOX_PATTERN = "[A-Za-z0-9_.-]{1,64}";
	private static final String DATE_PATTERN = "[0-9]{4}-[0-9]{2}-[0-9]{2}";

	private ContractValues() {
	}

	public static String requireToken(String token) {
		if (token == null || token.isBlank()) {
			throw ApiException.authRequired();
		}
		return token;
	}

	public static String bearer(String token) {
		return "Bearer " + requireToken(token);
	}

	public static String validateKey(String key) {
		if (key == null || !key.matches(KEY_PATTERN)) {
			throw ApiException.validation();
		}
		return key;
	}

	public static String reference(String value) {
		if (!isReference(value)) {
			throw ApiException.validation();
		}
		return value;
	}

	public static boolean isReference(String value) {
		return value != null && value.matches(REFERENCE_PATTERN);
	}

	public static String bizNo(String value) {
		if (value == null) {
			throw ApiException.validation();
		}
		String digits = value.replaceAll("[^0-9]", "");
		if (digits.length() != 10) {
			throw ApiException.validation();
		}
		return digits;
	}

	public static String optionalBizNo(String value) {
		if (value == null) {
			return null;
		}
		String digits = value.replaceAll("[^0-9]", "");
		return digits.length() == 10 ? digits : null;
	}

	public static CompletedReceipts paginateReceipts(List<CompletedReceipt> all, String cursor, int pageSize) {
		int offset = 0;
		if (cursor != null) {
			if (!cursor.matches("[0-9]{1,9}")) {
				throw ApiException.validation();
			}
			offset = Integer.parseInt(cursor);
		}
		if (offset >= all.size()) {
			return new CompletedReceipts(List.of(), null);
		}
		int end = Math.min(all.size(), offset + pageSize);
		String nextCursor = end < all.size() ? Integer.toString(end) : null;
		return new CompletedReceipts(all.subList(offset, end), nextCursor);
	}

	public static LocalDate boundaryDate(String value) {
		if (value == null) {
			return null;
		}
		try {
			if (value.matches(DATE_PATTERN)) {
				return LocalDate.parse(value);
			}
		}
		catch (DateTimeParseException e) {
			throw ApiException.validation();
		}
		throw ApiException.validation();
	}

	public static String validateMailboxId(String mailboxId) {
		if (mailboxId == null || !mailboxId.matches(MAILBOX_PATTERN)) {
			throw ApiException.validation();
		}
		return mailboxId;
	}

	public static String header(String value) {
		if (required(value).indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
			throw ApiException.validation();
		}
		return value;
	}

	public static String required(String value) {
		if (value == null || value.isBlank()) {
			throw ApiException.validation();
		}
		return value;
	}

	public static String present(String value) {
		return value == null || value.isBlank() ? null : value;
	}

	public static String normalizedName(String value) {
		return value.replaceAll("(?U)\\s+", "").toLowerCase(Locale.ROOT);
	}

	public static boolean includes(String value, String query) {
		return query == null || (value != null && value.contains(query));
	}

}
